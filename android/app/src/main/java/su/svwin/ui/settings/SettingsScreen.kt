package su.svwin.ui.settings

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt
import su.svwin.R
import su.svwin.config.Hwid
import su.svwin.data.AppLanguage
import su.svwin.data.AppSettings
import su.svwin.data.DnsMode
import su.svwin.data.DnsQueryStrategy
import su.svwin.data.DohUrl
import su.svwin.data.HwidMode
import su.svwin.data.HwidResolution
import su.svwin.data.Ipv6Mode
import su.svwin.data.LogLevel
import su.svwin.data.MtuMode
import su.svwin.data.RoutingMode
import su.svwin.data.ServerOrder
import su.svwin.data.ThemeMode
import su.svwin.ui.AppLocale
import su.svwin.ui.components.SvCard
import su.svwin.ui.components.SvErrorBanner
import su.svwin.ui.components.SvInfoRow
import su.svwin.ui.components.SvPill
import su.svwin.ui.components.SvPressableScale
import su.svwin.ui.components.SvSectionTitle
import su.svwin.ui.findActivity
import su.svwin.ui.motion.rememberSvHaptics
import su.svwin.ui.theme.SvRadius

/**
 * G-01: only settings that actually change app behaviour are shown.
 *
 * S9 groups them by what the user is trying to do: Connection (auto mode,
 * whitelist, probing), Network (IPv6, MTU, DNS, routing), Appearance,
 * Advanced (mux, keepalive, timeouts, HWID) and Diagnostics. Every setting
 * and its setter from the previous layout is preserved; only the order,
 * grouping and wording changed.
 */
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onOpenAbout: () -> Unit,
    onOpenApps: () -> Unit,
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val autoMtu by viewModel.autoMtu.collectAsStateWithLifecycle()
    val hwidValue by viewModel.hwidValue.collectAsStateWithLifecycle()
    val presetHwidValue by viewModel.presetHwidValue.collectAsStateWithLifecycle()
    val hwidSaveFailed by viewModel.hwidSaveFailed.collectAsStateWithLifecycle()
    val presetSaveFailed by viewModel.presetSaveFailed.collectAsStateWithLifecycle()
    val hwidPreview by viewModel.hwidPreview.collectAsStateWithLifecycle()
    val diagnosticsShareFailed by viewModel.diagnosticsShareFailed.collectAsStateWithLifecycle()
    val diagnosticsMessage by viewModel.diagnosticsMessage.collectAsStateWithLifecycle()
    val serverCount by viewModel.serverCount.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // One HWID row opens a dialog with the three choices; nothing about HWID
    // is spread over the screen. The draft is local until the user saves it.
    var hwidDialogOpen by rememberSaveable { mutableStateOf(false) }
    var hwidDraft by rememberSaveable { mutableStateOf("") }
    var hwidDraftTouched by rememberSaveable { mutableStateOf(false) }
    var confirmHwidReset by rememberSaveable { mutableStateOf(false) }
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }

    if (confirmHwidReset) {
        AlertDialog(
            onDismissRequest = { confirmHwidReset = false },
            title = { Text(stringResource(R.string.settings_hwid_reset_confirm_title)) },
            text = { Text(stringResource(R.string.settings_hwid_reset_confirm_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmHwidReset = false
                        viewModel.resetHwid()
                    },
                ) {
                    Text(stringResource(R.string.settings_hwid_reset_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmHwidReset = false }) {
                    Text(stringResource(R.string.settings_hwid_reset_cancel))
                }
            },
        )
    }

    if (hwidDialogOpen) {
        HwidDialog(
            current = hwidChoice(settings),
            draft = hwidDraft,
            touched = hwidDraftTouched,
            onDraftChange = {
                hwidDraft = it
                hwidDraftTouched = true
            },
            onDefault = {
                viewModel.applyHwidDefault()
                hwidDialogOpen = false
            },
            onDevice = {
                viewModel.applyHwidDevice()
                hwidDialogOpen = false
            },
            onCustom = {
                viewModel.applyHwidCustom(hwidDraft)
                hwidDialogOpen = false
            },
            onDismiss = { hwidDialogOpen = false },
        )
    }
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth(),
            // Bottom padding keeps the last card fully scrollable above the
            // navigation bar at fontScale 200 % (UX audit U4).
            contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Text(
                    text = stringResource(R.string.settings_title),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier
                        .padding(bottom = 8.dp)
                        .semantics { heading() },
                )
            }
            if (settings.hwidStorageError || settings.presetStorageError) {
                item {
                    SvErrorBanner(
                        message = stringResource(R.string.settings_hwid_storage_error),
                        onDismiss = viewModel::dismissHwidStorageError,
                    )
                }
            }
            if (hwidSaveFailed || presetSaveFailed) {
                item {
                    SvErrorBanner(
                        message = stringResource(R.string.settings_hwid_save_error),
                        onDismiss = viewModel::dismissHwidSaveError,
                    )
                }
            }
            if (diagnosticsShareFailed) {
                item {
                    SvErrorBanner(
                        message = stringResource(R.string.settings_diagnostics_share_error),
                        onDismiss = viewModel::dismissDiagnosticsShareError,
                    )
                }
            }
            diagnosticsMessage?.let { messageRes ->
                item {
                    NoticeBanner(
                        messageRes = messageRes,
                        onDismiss = viewModel::dismissDiagnosticsMessage,
                    )
                }
            }

            // ---------------------------------------------------------------
            // Connection: auto mode, whitelist, probing and reconnects.
            // ---------------------------------------------------------------
            item { SvSectionTitle(stringResource(R.string.settings_ui_section_connection)) }
            item {
                SettingsCard {
                    SwitchRow(
                        title = stringResource(R.string.settings_ui_auto_mode_full),
                        summary = stringResource(R.string.settings_ui_auto_mode_full_summary),
                        checked = settings.autoModeFull,
                        onCheckedChange = viewModel::setAutoModeFull,
                    )
                    if (settings.autoModeFull && serverCount > AUTO_MODE_MANY_SERVERS) {
                        HintText(
                            stringResource(
                                R.string.settings_ui_auto_mode_full_many,
                                serverCount,
                            ),
                        )
                    }
                    if (settings.autoModeFull) {
                        HintText(stringResource(R.string.settings_ui_auto_mode_rating))
                        SwitchRow(
                            title = stringResource(R.string.settings_ui_auto_mode_consider_speed),
                            summary = stringResource(
                                R.string.settings_ui_auto_mode_consider_speed_summary,
                            ),
                            checked = settings.autoModeConsiderSpeed,
                            onCheckedChange = viewModel::setAutoModeConsiderSpeed,
                        )
                    }
                    WhitelistGroup(
                        storedMarker = settings.whitelistMarker,
                        onMarkerCommit = viewModel::setWhitelistMarker,
                        lastResort = settings.whitelistLastResort,
                        onLastResortChange = viewModel::setWhitelistLastResort,
                        mobileChecked = settings.whitelistOnMobile,
                        onMobileChange = viewModel::setWhitelistOnMobile,
                    )
                    ChoiceChips(
                        labelRes = R.string.settings_server_order,
                        options = listOf(
                            R.string.settings_server_order_list to
                                (settings.serverOrder == ServerOrder.LIST),
                            R.string.settings_server_order_ping to
                                (settings.serverOrder == ServerOrder.PING),
                        ),
                        onSelect = { index ->
                            viewModel.setServerOrder(
                                if (index == 0) ServerOrder.LIST else ServerOrder.PING,
                            )
                        },
                    )
                    HintText(stringResource(R.string.settings_ui_server_order_hint))
                    SliderRow(
                        title = stringResource(R.string.settings_max_attempts),
                        summary = stringResource(R.string.settings_max_attempts_summary),
                        value = settings.maxAttempts.toFloat(),
                        valueRange = AppSettings.MAX_ATTEMPTS_MIN.toFloat()..
                            AppSettings.MAX_ATTEMPTS_MAX.toFloat(),
                        steps = MAX_ATTEMPTS_STEPS,
                        valueText = { it.roundToInt().toString() },
                        onValueChangeFinished = { viewModel.setMaxAttempts(it.roundToInt()) },
                    )
                    SwitchRow(
                        title = stringResource(R.string.settings_health_check),
                        summary = stringResource(R.string.settings_health_check_summary),
                        checked = settings.healthCheck,
                        onCheckedChange = viewModel::setHealthCheck,
                    )
                    SwitchRow(
                        title = stringResource(R.string.settings_watchdog),
                        summary = stringResource(R.string.settings_watchdog_summary),
                        checked = settings.watchdog,
                        onCheckedChange = viewModel::setWatchdog,
                        divider = false,
                    )
                }
            }

            // ---------------------------------------------------------------
            // Network: IPv6, MTU, DNS, routing and LAN bypass.
            // ---------------------------------------------------------------
            item { SvSectionTitle(stringResource(R.string.settings_ui_section_network)) }
            item {
                SettingsCard {
                    SvInfoRow(
                        title = stringResource(R.string.settings_tunnel_mode),
                        value = stringResource(R.string.settings_tunnel_mode_vpn),
                    )
                    ChoiceChips(
                        labelRes = R.string.settings_ipv6_mode,
                        options = listOf(
                            R.string.settings_ipv6_auto to (settings.ipv6Mode == Ipv6Mode.AUTO),
                            R.string.settings_ipv6_on to (settings.ipv6Mode == Ipv6Mode.ON),
                            R.string.settings_ipv6_off to (settings.ipv6Mode == Ipv6Mode.OFF),
                        ),
                        onSelect = { index ->
                            viewModel.setIpv6Mode(
                                when (index) {
                                    0 -> Ipv6Mode.AUTO
                                    1 -> Ipv6Mode.ON
                                    else -> Ipv6Mode.OFF
                                },
                            )
                        },
                    )
                    HintText(stringResource(R.string.settings_ipv6_mode_summary))
                    ChoiceChips(
                        labelRes = R.string.settings_mtu,
                        options = listOf(
                            R.string.settings_mtu_auto to (settings.mtuMode == MtuMode.AUTO),
                            R.string.settings_mtu_manual to (settings.mtuMode == MtuMode.MANUAL),
                        ),
                        onSelect = { index ->
                            viewModel.setMtuMode(
                                if (index == 0) MtuMode.AUTO else MtuMode.MANUAL,
                            )
                        },
                    )
                    HintText(stringResource(R.string.settings_mtu_mode_summary))
                    if (settings.mtuMode == MtuMode.AUTO) {
                        // Only the computed value is shown: the slider would
                        // suggest an override the mode ignores.
                        SvInfoRow(
                            title = stringResource(R.string.settings_mtu_auto_value),
                            value = autoMtu?.mtu?.toString() ?: "…",
                            divider = false,
                        )
                        val networkMtu = autoMtu?.networkMtu
                        HintText(
                            if (networkMtu != null) {
                                stringResource(R.string.settings_mtu_auto_network, networkMtu)
                            } else {
                                stringResource(R.string.settings_mtu_auto_network_unknown)
                            },
                        )
                    } else {
                        SliderRow(
                            title = stringResource(R.string.settings_mtu),
                            summary = stringResource(R.string.settings_mtu_summary),
                            value = settings.mtu.toFloat(),
                            valueRange = AppSettings.MTU_MIN.toFloat()..AppSettings.MTU_MAX.toFloat(),
                            steps = MTU_STEPS,
                            valueText = { it.roundToInt().toString() },
                            onValueChangeFinished = { viewModel.setMtu(it.roundToInt()) },
                        )
                    }
                    ChoiceChips(
                        labelRes = R.string.settings_dns_mode,
                        options = listOf(
                            R.string.settings_dns_system to (settings.dnsMode == DnsMode.SYSTEM),
                            R.string.settings_dns_doh to (settings.dnsMode == DnsMode.DOH),
                        ),
                        onSelect = { index ->
                            viewModel.setDnsMode(if (index == 0) DnsMode.SYSTEM else DnsMode.DOH)
                        },
                    )
                    if (settings.dnsMode == DnsMode.DOH) {
                        DohUrlField(
                            stored = settings.dohUrl,
                            onCommit = viewModel::setDohUrl,
                        )
                    }
                    ChoiceChips(
                        labelRes = R.string.settings_dns_query_strategy,
                        options = listOf(
                            R.string.settings_dns_query_auto to
                                (settings.dnsQueryStrategy == DnsQueryStrategy.AUTO),
                            R.string.settings_dns_query_ipv4 to
                                (settings.dnsQueryStrategy == DnsQueryStrategy.IPV4),
                            R.string.settings_dns_query_ipv6 to
                                (settings.dnsQueryStrategy == DnsQueryStrategy.IPV6),
                        ),
                        onSelect = { index ->
                            viewModel.setDnsQueryStrategy(
                                when (index) {
                                    0 -> DnsQueryStrategy.AUTO
                                    1 -> DnsQueryStrategy.IPV4
                                    else -> DnsQueryStrategy.IPV6
                                },
                            )
                        },
                    )
                    HintText(stringResource(R.string.settings_ui_dns_strategy_hint))
                    ChoiceChips(
                        labelRes = R.string.settings_routing_mode,
                        options = listOf(
                            R.string.settings_routing_all to (settings.routingMode == RoutingMode.ALL),
                            R.string.settings_routing_selected to
                                (settings.routingMode == RoutingMode.SELECTED_APPS),
                            R.string.settings_routing_except_selected to
                                (settings.routingMode == RoutingMode.EXCEPT_SELECTED),
                        ),
                        onSelect = { index ->
                            viewModel.setRoutingMode(
                                when (index) {
                                    0 -> RoutingMode.ALL
                                    1 -> RoutingMode.SELECTED_APPS
                                    else -> RoutingMode.EXCEPT_SELECTED
                                },
                            )
                        },
                    )
                    HintText(stringResource(R.string.settings_ui_routing_hint))
                    if (settings.routingMode != RoutingMode.ALL) {
                        ActionRow(
                            titleRes = R.string.settings_per_app,
                            summary = stringResource(
                                if (settings.routingMode == RoutingMode.SELECTED_APPS) {
                                    R.string.settings_per_app_selected_summary
                                } else {
                                    R.string.settings_per_app_excluded_summary
                                },
                                settings.selectedApps.size,
                            ),
                            icon = Icons.AutoMirrored.Filled.List,
                            onClick = onOpenApps,
                        )
                    }
                    SwitchRow(
                        title = stringResource(R.string.settings_lan_bypass),
                        summary = stringResource(R.string.settings_lan_bypass_summary),
                        checked = settings.lanBypass,
                        onCheckedChange = viewModel::setLanBypass,
                        divider = false,
                    )
                }
            }

            // ---------------------------------------------------------------
            // Appearance.
            // ---------------------------------------------------------------
            item { SvSectionTitle(stringResource(R.string.settings_ui_section_appearance)) }
            item {
                SettingsCard {
                    ChoiceChips(
                        labelRes = R.string.settings_theme,
                        options = listOf(
                            R.string.settings_theme_system to (settings.themeMode == ThemeMode.SYSTEM),
                            R.string.settings_theme_light to (settings.themeMode == ThemeMode.LIGHT),
                            R.string.settings_theme_dark to (settings.themeMode == ThemeMode.DARK),
                            R.string.settings_theme_amoled to (settings.themeMode == ThemeMode.AMOLED),
                        ),
                        onSelect = { index ->
                            viewModel.setThemeMode(
                                when (index) {
                                    0 -> ThemeMode.SYSTEM
                                    1 -> ThemeMode.LIGHT
                                    2 -> ThemeMode.DARK
                                    else -> ThemeMode.AMOLED
                                },
                            )
                        },
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        SwitchRow(
                            title = stringResource(R.string.settings_dynamic_color),
                            summary = stringResource(R.string.settings_dynamic_color_summary),
                            checked = settings.dynamicColor,
                            onCheckedChange = viewModel::setDynamicColor,
                        )
                    }
                    ChoiceChips(
                        labelRes = R.string.settings_language,
                        options = listOf(
                            R.string.settings_language_system to
                                (settings.language == AppLanguage.SYSTEM),
                            R.string.settings_language_ru to (settings.language == AppLanguage.RU),
                            R.string.settings_language_en to (settings.language == AppLanguage.EN),
                        ),
                        onSelect = { index ->
                            val language = when (index) {
                                0 -> AppLanguage.SYSTEM
                                1 -> AppLanguage.RU
                                else -> AppLanguage.EN
                            }
                            viewModel.setLanguage(language)
                            // attachBaseContext applies the language on the next
                            // activity creation; the mirror is written first.
                            AppLocale.persist(context, language)
                            context.findActivity()?.recreate()
                        },
                    )
                    SwitchRow(
                        title = stringResource(R.string.settings_show_speed),
                        summary = stringResource(R.string.settings_show_speed_summary),
                        checked = settings.showSpeed,
                        onCheckedChange = viewModel::setShowSpeed,
                    )
                    SwitchRow(
                        title = stringResource(R.string.settings_compact_list),
                        summary = stringResource(R.string.settings_compact_list_summary),
                        checked = settings.compactList,
                        onCheckedChange = viewModel::setCompactList,
                        divider = false,
                    )
                }
            }

            // ---------------------------------------------------------------
            // Advanced: mux, keepalive, timeouts and HWID, collapsed by default
            // so the everyday screen stays short.
            // ---------------------------------------------------------------
            item {
                CollapsibleCard(
                    title = stringResource(R.string.settings_ui_section_advanced),
                    summary = stringResource(R.string.settings_ui_advanced_summary),
                    expanded = advancedExpanded,
                    onExpandedChange = { advancedExpanded = it },
                ) {
                    SwitchRow(
                        title = stringResource(R.string.settings_mux),
                        summary = stringResource(R.string.settings_mux_summary),
                        checked = settings.muxEnabled,
                        onCheckedChange = viewModel::setMuxEnabled,
                    )
                    if (settings.muxEnabled) {
                        SliderRow(
                            title = stringResource(R.string.settings_mux_concurrency),
                            summary = stringResource(R.string.settings_mux_concurrency_summary),
                            value = settings.muxConcurrency.toFloat(),
                            valueRange = AppSettings.MUX_CONCURRENCY_MIN.toFloat()..
                                AppSettings.MUX_CONCURRENCY_MAX.toFloat(),
                            steps = MUX_CONCURRENCY_STEPS,
                            valueText = { it.roundToInt().toString() },
                            onValueChangeFinished = {
                                viewModel.setMuxConcurrency(it.roundToInt())
                            },
                        )
                    }
                    val secondsUnit = stringResource(R.string.settings_unit_seconds)
                    SliderRow(
                        title = stringResource(R.string.settings_keepalive),
                        summary = stringResource(R.string.settings_keepalive_summary),
                        value = settings.keepaliveSeconds.toFloat(),
                        valueRange = AppSettings.KEEPALIVE_MIN.toFloat()..
                            AppSettings.KEEPALIVE_MAX.toFloat(),
                        steps = KEEPALIVE_STEPS,
                        valueText = { "${it.roundToInt()} $secondsUnit" },
                        onValueChangeFinished = { viewModel.setKeepalive(it.roundToInt()) },
                    )
                    SliderRow(
                        title = stringResource(R.string.settings_check_timeout),
                        summary = stringResource(R.string.settings_check_timeout_summary),
                        value = settings.checkTimeoutSeconds.toFloat(),
                        valueRange = AppSettings.CHECK_TIMEOUT_MIN.toFloat()..
                            AppSettings.CHECK_TIMEOUT_MAX.toFloat(),
                        steps = CHECK_TIMEOUT_STEPS,
                        valueText = { "$it $secondsUnit" },
                        onValueChangeFinished = { viewModel.setCheckTimeout(it.roundToInt()) },
                    )
                    SubGroupHeading(
                        titleRes = R.string.settings_ui_hwid_title,
                        summaryRes = R.string.settings_ui_hwid_summary,
                    )
                    ActionRow(
                        titleRes = R.string.settings_hwid_row,
                        summary = stringResource(
                            R.string.settings_hwid_row_summary,
                            stringResource(hwidChoiceLabelRes(hwidChoice(settings))),
                            hwidPreviewText(hwidPreview, gateInvalid = false),
                        ),
                        icon = Icons.Filled.Edit,
                        onClick = {
                            hwidDraft = when (settings.hwidMode) {
                                HwidMode.PRESET -> presetHwidValue
                                else -> hwidValue
                            }
                            hwidDraftTouched = false
                            hwidDialogOpen = true
                        },
                        divider = false,
                    )
                }
            }

            // ---------------------------------------------------------------
            // Diagnostics.
            // ---------------------------------------------------------------
            item { SvSectionTitle(stringResource(R.string.settings_ui_section_diagnostics)) }
            item {
                SettingsCard {
                    ChoiceChips(
                        labelRes = R.string.settings_log_level,
                        options = listOf(
                            R.string.settings_log_level_error to
                                (settings.logLevel == LogLevel.ERROR),
                            R.string.settings_log_level_warn to
                                (settings.logLevel == LogLevel.WARN),
                            R.string.settings_log_level_info to
                                (settings.logLevel == LogLevel.INFO),
                            R.string.settings_log_level_debug to
                                (settings.logLevel == LogLevel.DEBUG),
                        ),
                        onSelect = { index ->
                            viewModel.setLogLevel(
                                when (index) {
                                    0 -> LogLevel.ERROR
                                    1 -> LogLevel.WARN
                                    2 -> LogLevel.INFO
                                    else -> LogLevel.DEBUG
                                },
                            )
                        },
                    )
                    HintText(stringResource(R.string.settings_log_level_summary))
                    SwitchRow(
                        title = stringResource(R.string.settings_log_server_switches),
                        summary = stringResource(R.string.settings_log_server_switches_summary),
                        checked = settings.logServerSwitches,
                        onCheckedChange = viewModel::setLogServerSwitches,
                    )
                    ActionRow(
                        titleRes = R.string.settings_diagnostics_share,
                        summary = stringResource(R.string.settings_diagnostics_share_summary),
                        icon = Icons.Filled.Share,
                        onClick = { viewModel.shareDiagnostics(context) },
                    )
                    ActionRow(
                        titleRes = R.string.settings_logs_export,
                        summary = stringResource(R.string.settings_logs_export_summary),
                        icon = Icons.AutoMirrored.Filled.Send,
                        onClick = { viewModel.exportLogs(context) },
                    )
                    ActionRow(
                        titleRes = R.string.settings_dns_cache_clear,
                        summary = stringResource(R.string.settings_dns_cache_clear_summary),
                        icon = Icons.Filled.Refresh,
                        onClick = viewModel::clearDnsCache,
                    )
                    ActionRow(
                        titleRes = R.string.settings_hwid_reset,
                        summary = stringResource(R.string.settings_hwid_reset_summary),
                        icon = Icons.Filled.Delete,
                        onClick = { confirmHwidReset = true },
                        divider = false,
                    )
                }
            }

            // ---------------------------------------------------------------
            // About.
            // ---------------------------------------------------------------
            item { SvSectionTitle(stringResource(R.string.settings_ui_section_about)) }
            item { AboutCard(onOpenAbout) }
        }
    }
}

/**
 * Whitelist subsection: the marker field and both policies grouped under one
 * heading, with a pill naming the current policy so the group reads as one
 * block instead of three unrelated switches.
 */
@Composable
private fun WhitelistGroup(
    storedMarker: String,
    onMarkerCommit: (String) -> Unit,
    lastResort: Boolean,
    onLastResortChange: (Boolean) -> Unit,
    mobileChecked: Boolean,
    onMobileChange: (Boolean) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = stringResource(R.string.settings_ui_whitelist_title),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = stringResource(R.string.settings_ui_whitelist_summary),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SvPill(
            text = stringResource(
                if (lastResort) {
                    R.string.settings_ui_whitelist_state_last_resort
                } else {
                    R.string.settings_ui_whitelist_state_shared
                },
            ),
        )
    }
    WhitelistMarkerField(stored = storedMarker, onCommit = onMarkerCommit)
    SwitchRow(
        title = stringResource(R.string.settings_whitelist_last_resort),
        summary = stringResource(R.string.settings_whitelist_last_resort_summary),
        checked = lastResort,
        onCheckedChange = onLastResortChange,
    )
    SwitchRow(
        title = stringResource(R.string.settings_ui_whitelist_mobile),
        summary = stringResource(R.string.settings_ui_whitelist_mobile_summary),
        checked = mobileChecked,
        onCheckedChange = onMobileChange,
    )
}

/** Small heading that opens a subgroup inside a card (HWID in Advanced). */
@Composable
private fun SubGroupHeading(@StringRes titleRes: Int, @StringRes summaryRes: Int) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, top = 8.dp, end = 16.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = stringResource(titleRes),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = stringResource(summaryRes),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Aurora Glass card whose content is disclosed by its header. The header row
 * is the only control; the body animates in place, so the scroll position of
 * the screen above it never jumps to a different section.
 */
@Composable
private fun CollapsibleCard(
    title: String,
    summary: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val haptics = rememberSvHaptics()
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        label = "settingsAdvancedChevron",
    )
    SvCard(
        contentPadding = PaddingValues(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    onClickLabel = stringResource(
                        if (expanded) {
                            R.string.settings_ui_advanced_collapse
                        } else {
                            R.string.settings_ui_advanced_expand
                        },
                    ),
                    role = Role.Button,
                    onClick = {
                        haptics.tap()
                        onExpandedChange(!expanded)
                    },
                )
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.rotate(chevronRotation),
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                content = content,
            )
        }
    }
}

/** About entry: one full-width pressable row with haptics and a chevron. */
@Composable
private fun AboutCard(onOpenAbout: () -> Unit) {
    SvPressableScale(
        onClick = onOpenAbout,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(SvRadius.card),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Icon(
            imageVector = Icons.Filled.Info,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.settings_about_row),
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = stringResource(R.string.settings_about_row_summary),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Aurora Glass card that groups one settings section. */
@Composable
private fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
    SvCard(
        contentPadding = PaddingValues(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        content = content,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChoiceChips(
    @StringRes labelRes: Int,
    options: List<Pair<Int, Boolean>>,
    onSelect: (Int) -> Unit,
) {
    val haptics = rememberSvHaptics()
    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text(
            text = stringResource(labelRes),
            style = MaterialTheme.typography.bodyLarge,
        )
        // Wrap instead of a horizontal scroll: at fontScale 200 % the last
        // segment was cut off with no scroll affordance (UX audit U4).
        FlowRow(
            modifier = Modifier
                .padding(top = 8.dp)
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            options.forEachIndexed { index, (optionLabelRes, selected) ->
                FilterChip(
                    selected = selected,
                    onClick = {
                        haptics.select()
                        onSelect(index)
                    },
                    label = { Text(stringResource(optionLabelRes)) },
                )
            }
        }
    }
}

/** Slider row with a live value label; the value is persisted on release. */
@Composable
private fun SliderRow(
    title: String,
    summary: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
    valueText: (Float) -> String,
    onValueChangeFinished: (Float) -> Unit,
    divider: Boolean = true,
) {
    val haptics = rememberSvHaptics()
    var draft by remember(value) { mutableFloatStateOf(value) }
    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = valueText(draft),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Slider(
            value = draft,
            onValueChange = { draft = it },
            valueRange = valueRange,
            steps = steps,
            onValueChangeFinished = {
                haptics.select()
                onValueChangeFinished(draft)
            },
            // Without a name TalkBack only says a percentage: every slider
            // here must announce its setting and the value in its own unit.
            modifier = Modifier.semantics {
                contentDescription = title
                stateDescription = valueText(draft)
            },
        )
        if (divider) HorizontalDivider()
    }
}

@Composable
private fun HintText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

/**
 * Whitelist marker input: the word/symbol/phrase that marks the provider's
 * limited servers, comma-separated. Persisted on every change - the marker
 * also drives the list badges and the ping sort, so a delayed save would show
 * a stale classification.
 */
@Composable
private fun WhitelistMarkerField(stored: String, onCommit: (String) -> Unit) {
    var draft by rememberSaveable { mutableStateOf(stored) }
    // External changes (a reset, a restored backup) reach the field, but our
    // own per-keystroke write does not re-key the state and move the cursor.
    LaunchedEffect(stored) {
        if (stored != draft) draft = stored
    }
    OutlinedTextField(
        value = draft,
        onValueChange = { value ->
            draft = value
            onCommit(value)
        },
        label = { Text(stringResource(R.string.settings_whitelist_marker)) },
        supportingText = {
            Text(
                text = stringResource(R.string.settings_whitelist_marker_hint),
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
    )
}

/**
 * DoH endpoint input. The draft stays local while it is invalid; a valid URL
 * is persisted immediately. Errors appear only after the user typed.
 */
@Composable
private fun DohUrlField(stored: String, onCommit: (String) -> Unit) {
    var draft by rememberSaveable(stored) { mutableStateOf(stored) }
    var touched by rememberSaveable { mutableStateOf(false) }
    val validation = DohUrl.validate(draft)
    val invalid = validation as? DohUrl.Validation.Invalid
    val showError = touched && invalid != null
    OutlinedTextField(
        value = draft,
        onValueChange = { value ->
            draft = value
            touched = true
            if (DohUrl.validate(value) is DohUrl.Validation.Valid) onCommit(value.trim())
        },
        label = { Text(stringResource(R.string.settings_dns_doh_url)) },
        isError = showError,
        supportingText = {
            Text(
                text = if (touched && invalid != null) {
                    dohSupportingText(invalid.reason)
                } else {
                    stringResource(R.string.settings_dns_doh_hint)
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
    )
}

@Composable
private fun dohSupportingText(reason: DohUrl.Reason): String = when (reason) {
    DohUrl.Reason.EMPTY -> stringResource(R.string.settings_dns_error_empty)
    DohUrl.Reason.NOT_HTTPS -> stringResource(R.string.settings_dns_error_https)
    DohUrl.Reason.NO_HOST -> stringResource(R.string.settings_dns_error_host)
}

/** The three HWID choices of the settings dialog. */
private enum class HwidChoice { DEFAULT, DEVICE, CUSTOM }

/**
 * Current choice for the stored settings. `preset` has no option of its own
 * (the dialog only offers the three user-facing values): it shows up as the
 * custom entry so an old preset can be seen and re-saved.
 */
private fun hwidChoice(settings: AppSettings): HwidChoice = when {
    settings.hwidMode == HwidMode.AUTO -> HwidChoice.DEVICE
    settings.hwidMode == HwidMode.CUSTOM &&
        settings.hwidValue.trim() == AppSettings.DEFAULT_HWID -> HwidChoice.DEFAULT
    else -> HwidChoice.CUSTOM
}

@StringRes
private fun hwidChoiceLabelRes(choice: HwidChoice): Int = when (choice) {
    HwidChoice.DEFAULT -> R.string.settings_hwid_option_default
    HwidChoice.DEVICE -> R.string.settings_hwid_option_device
    HwidChoice.CUSTOM -> R.string.settings_hwid_option_custom
}

/**
 * HWID picker: one of the three choices, with the custom value entered here
 * instead of in a field spread over the screen. Picking a fixed value applies
 * it immediately; a custom value is validated and saved explicitly.
 */
@Composable
private fun HwidDialog(
    current: HwidChoice,
    draft: String,
    touched: Boolean,
    onDraftChange: (String) -> Unit,
    onDefault: () -> Unit,
    onDevice: () -> Unit,
    onCustom: () -> Unit,
    onDismiss: () -> Unit,
) {
    var customSelected by rememberSaveable { mutableStateOf(current == HwidChoice.CUSTOM) }
    val validation = Hwid.validate(draft)
    val showError = touched && validation is Hwid.Validation.Invalid
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_hwid_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                HwidOptionRow(
                    labelRes = R.string.settings_hwid_option_default,
                    summaryRes = R.string.settings_hwid_option_default_summary,
                    selected = current == HwidChoice.DEFAULT && !customSelected,
                    onClick = onDefault,
                )
                HwidOptionRow(
                    labelRes = R.string.settings_hwid_option_device,
                    summaryRes = R.string.settings_hwid_option_device_summary,
                    selected = current == HwidChoice.DEVICE && !customSelected,
                    onClick = onDevice,
                )
                HwidOptionRow(
                    labelRes = R.string.settings_hwid_option_custom,
                    summaryRes = R.string.settings_hwid_option_custom_summary,
                    selected = customSelected,
                    onClick = { customSelected = true },
                )
                if (customSelected) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = onDraftChange,
                        label = { Text(stringResource(R.string.settings_hwid_value)) },
                        isError = showError,
                        supportingText = {
                            Text(
                                text = if (showError) {
                                    hwidSupportingText(validation)
                                } else {
                                    stringResource(R.string.settings_hwid_hint)
                                },
                            )
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            if (customSelected) {
                TextButton(
                    onClick = onCustom,
                    enabled = validation is Hwid.Validation.Valid,
                ) {
                    Text(stringResource(R.string.settings_hwid_save))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.settings_hwid_cancel))
            }
        },
    )
}

@Composable
private fun HwidOptionRow(
    @StringRes labelRes: Int,
    @StringRes summaryRes: Int,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onClick, role = Role.RadioButton)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(modifier = Modifier.padding(start = 8.dp)) {
            Text(text = stringResource(labelRes), style = MaterialTheme.typography.bodyLarge)
            Text(
                text = stringResource(summaryRes),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun hwidSupportingText(validation: Hwid.Validation): String = when (validation) {
    is Hwid.Validation.Invalid -> when (validation.reason) {
        Hwid.Reason.EMPTY -> stringResource(R.string.settings_hwid_error_empty)
        Hwid.Reason.TOO_LONG -> stringResource(R.string.settings_hwid_error_too_long)
        Hwid.Reason.NON_ASCII -> stringResource(R.string.settings_hwid_error_non_ascii)
        Hwid.Reason.FORBIDDEN_CHARACTER -> stringResource(R.string.settings_hwid_error_forbidden)
    }

    Hwid.Validation.Valid -> stringResource(R.string.settings_hwid_hint)
}

@Composable
private fun hwidPreviewText(resolution: HwidResolution, gateInvalid: Boolean): String =
    when (resolution) {
        is HwidResolution.Resolved -> resolution.hwid
        HwidResolution.MissingAndroidId ->
            stringResource(R.string.settings_hwid_preview_unavailable)

        HwidResolution.InvalidValue -> if (gateInvalid) {
            stringResource(R.string.settings_hwid_preview_invalid)
        } else {
            // Nothing was typed yet: a dash is not an error message.
            HWID_PREVIEW_PENDING
        }
    }

private const val HWID_PREVIEW_PENDING = "—"

@Composable
private fun NoticeBanner(@StringRes messageRes: Int, onDismiss: () -> Unit) {
    Banner(
        messageRes = messageRes,
        onDismiss = onDismiss,
        container = MaterialTheme.colorScheme.secondaryContainer,
        content = MaterialTheme.colorScheme.onSecondaryContainer,
        assertive = false,
    )
}

@Composable
private fun Banner(
    @StringRes messageRes: Int,
    onDismiss: () -> Unit,
    container: androidx.compose.ui.graphics.Color,
    content: androidx.compose.ui.graphics.Color,
    assertive: Boolean,
) {
    androidx.compose.material3.Surface(
        shape = MaterialTheme.shapes.medium,
        color = container,
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                liveRegion = if (assertive) LiveRegionMode.Assertive else LiveRegionMode.Polite
            },
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(messageRes),
                style = MaterialTheme.typography.bodyMedium,
                color = content,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.error_banner_dismiss))
            }
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    summary: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    divider: Boolean = true,
) {
    val haptics = rememberSvHaptics()
    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .toggleable(
                    value = checked,
                    role = Role.Switch,
                    onValueChange = {
                        haptics.select()
                        onCheckedChange(it)
                    },
                )
                .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = checked, onCheckedChange = null)
        }
        if (divider) HorizontalDivider()
    }
}

/** Tappable settings row that runs an action instead of toggling a value. */
@Composable
private fun ActionRow(
    @StringRes titleRes: Int,
    summary: String,
    icon: ImageVector,
    onClick: () -> Unit,
    divider: Boolean = true,
) {
    val haptics = rememberSvHaptics()
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    role = Role.Button,
                    onClick = {
                        haptics.tap()
                        onClick()
                    },
                )
                // One focus stop: the icon and both texts are one button.
                .semantics(mergeDescendants = true) {}
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(text = stringResource(titleRes), style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (divider) HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
    }
}

// Above one parallel probe wave the full-auto check visibly stretches.
private const val AUTO_MODE_MANY_SERVERS = 16

// Discrete Slider steps: number of stops strictly between the range ends.
private const val MTU_STEPS = (AppSettings.MTU_MAX - AppSettings.MTU_MIN) / 10 - 1
private const val CHECK_TIMEOUT_STEPS =
    AppSettings.CHECK_TIMEOUT_MAX - AppSettings.CHECK_TIMEOUT_MIN - 1
private const val MAX_ATTEMPTS_STEPS =
    AppSettings.MAX_ATTEMPTS_MAX - AppSettings.MAX_ATTEMPTS_MIN - 1
private const val MUX_CONCURRENCY_STEPS =
    AppSettings.MUX_CONCURRENCY_MAX - AppSettings.MUX_CONCURRENCY_MIN - 1

// Keepalive slider moves in 5 s steps over the 10..120 s range.
private const val KEEPALIVE_STEP_SECONDS = 5
private const val KEEPALIVE_STEPS =
    (AppSettings.KEEPALIVE_MAX - AppSettings.KEEPALIVE_MIN) / KEEPALIVE_STEP_SECONDS - 1
