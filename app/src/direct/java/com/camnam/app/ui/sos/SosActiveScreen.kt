package com.camnam.app.ui.sos

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Emergency
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.camnam.app.R
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.engine.location.LocationOutcome
import com.camnam.app.ui.navigation.MainShellPolicy
import com.camnam.app.ui.theme.CamNamCard
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamShapes
import com.camnam.app.ui.theme.CamNamSpacing
import com.camnam.app.ui.theme.CamNamTextStyles
import com.camnam.app.ui.theme.LtrIsolated
import com.camnam.app.ui.theme.tabularNumbers
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * Full-screen `S06` Active SOS Tracking modal (`docs/UI_UX_SPEC.md §3 S06`, `src/direct` ONLY).
 */
@Composable
fun SosActiveScreen(
    viewModel: SosViewModel,
    applyTopInset: Boolean,
    onNavigateAway: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current

    BackHandler {
        onNavigateAway()
    }

    LaunchedEffect(uiState.safetyState) {
        if (uiState.safetyState !is SafetyState.SosActive) {
            onDismiss()
        }
    }

    val activeState = uiState.safetyState as? SafetyState.SosActive
    val activeStartMs = activeState?.startedAtElapsedMs
    var nowElapsedMs by remember(activeStartMs) {
        mutableLongStateOf(viewModel.currentElapsedMs())
    }
    LaunchedEffect(activeStartMs, lifecycleOwner) {
        if (activeStartMs != null) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    nowElapsedMs = viewModel.currentElapsedMs()
                    delay(1_000L)
                }
            }
        }
    }

    val topBarInsets = if (applyTopInset) {
        WindowInsets.statusBars
            .union(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
    } else {
        WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
    }
    val bottomInsets = WindowInsets.navigationBars
        .union(WindowInsets.displayCutout)
        .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)

    val elapsedFormatted = activeStartMs?.let {
        MainShellPolicy.formatElapsedDuration(nowElapsedMs - it)
    } ?: "00:00:00"

    val session = uiState.sosTrackingSession
    val capRemainingMs = if (session != null) {
        SosPolicy.remainingTrackingCapMs(
            startedAtElapsedMs = session.startedAtElapsedMs,
            maxDurationMs = session.maxDurationMs,
            nowElapsedMs = nowElapsedMs,
        )
    } else if (activeStartMs != null) {
        SosPolicy.remainingTrackingCapMs(
            startedAtElapsedMs = activeStartMs,
            maxDurationMs = SosPolicy.SOS_TRACKING_CAP_MS,
            nowElapsedMs = nowElapsedMs,
        )
    } else {
        0L
    }
    val capRemainingFormatted = MainShellPolicy.formatElapsedDuration(capRemainingMs)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(CamNamColors.SurfaceBase),
    ) {
        // Full-bleed SosCrimson status bar
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = CamNamColors.SosCrimson,
            contentColor = CamNamColors.OnSos,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(topBarInsets)
                    .heightIn(min = 56.dp)
                    .padding(horizontal = CamNamSpacing.Sm, vertical = CamNamSpacing.Xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
            ) {
                IconButton(
                    onClick = onNavigateAway,
                    modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                    )
                }
                Icon(
                    imageVector = Icons.Rounded.Emergency,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(CamNamSpacing.Xs))
                Text(
                    text = stringResource(
                        if (uiState.safeSimulationEnabled) {
                            R.string.sos_active_sim_header
                        } else {
                            R.string.sos_active_header
                        },
                    ),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .windowInsetsPadding(bottomInsets)
                .padding(CamNamSpacing.Lg),
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xl),
        ) {
            // Hero elapsed timer card
            CamNamCard(
                containerColor = CamNamColors.SosContainer,
                contentColor = CamNamColors.OnSosContainer,
                borderColor = CamNamColors.SosCrimsonBright,
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                ) {
                    Text(
                        text = stringResource(R.string.sos_active_elapsed_label),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    LtrIsolated {
                        Text(
                            text = elapsedFormatted,
                            style = MaterialTheme.typography.displayLarge.tabularNumbers(),
                            color = CamNamColors.OnSosContainer,
                        )
                    }
                }
            }

            // Active status summary card
            CamNamCard {
                Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md)) {
                    val notifiedCount = activeState?.notifiedContactsCount ?: 0
                    val failedCount = activeState?.failedContactsCount ?: 0
                    val configuredCount = uiState.contacts.size.coerceIn(0, SosPolicy.MAX_CONTACTS)
                    val denominator = maxOf(configuredCount, notifiedCount, 1)
                    val ratioText = pluralStringResource(
                        R.plurals.sos_active_notified_ratio,
                        notifiedCount,
                        notifiedCount,
                        denominator,
                    )
                    val contactSummaryValue = if (failedCount > 0) {
                        "$ratioText (${stringResource(R.string.sos_active_delivery_failed_suffix, failedCount)})"
                    } else {
                        ratioText
                    }
                    SummaryRow(
                        label = stringResource(R.string.sos_active_contacts_label),
                        value = contactSummaryValue,
                    )
                    HorizontalDivider(color = CamNamColors.OutlineVariant)
                    SummaryRow(
                        label = stringResource(R.string.sos_active_autocall_label),
                        value = stringResource(
                            if (activeState?.autoCallPlaced == true) {
                                R.string.sos_active_autocall_placed
                            } else {
                                R.string.sos_active_autocall_off
                            },
                        ),
                    )
                    HorizontalDivider(color = CamNamColors.OutlineVariant)
                    Column(verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs)) {
                        Text(
                            text = stringResource(R.string.sos_active_location_label),
                            style = MaterialTheme.typography.labelLarge,
                            color = CamNamColors.OnSurfaceVariant,
                        )
                        val liveLocSnap = uiState.lastLocationSnapshot?.takeIf { snap ->
                            activeStartMs != null && snap.acquiredAtElapsedMs >= activeStartMs
                        }
                        when (val outcome = liveLocSnap?.outcome) {
                            null -> Text(
                                text = stringResource(R.string.sos_active_location_waiting),
                                style = MaterialTheme.typography.bodyMedium,
                                color = CamNamColors.OnSurface,
                            )

                            is LocationOutcome.Coordinates -> {
                                val timeStr = remember(liveLocSnap.acquiredAtEpochMs) {
                                    SimpleDateFormat("HH:mm:ss", Locale.US)
                                        .format(Date(liveLocSnap.acquiredAtEpochMs))
                                }
                                val accMeters = if (outcome.accuracyMeters.isFinite() && outcome.accuracyMeters >= 0f) {
                                    outcome.accuracyMeters.toInt()
                                } else {
                                    0
                                }
                                Text(
                                    text = stringResource(R.string.sos_active_location_coords, accMeters, timeStr),
                                    style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                                    color = CamNamColors.OnSurface,
                                )
                                LtrIsolated {
                                    Text(
                                        text = SosPolicy.formatCoordinatesTuple(
                                            outcome.latitude,
                                            outcome.longitude,
                                        ),
                                        style = CamNamTextStyles.MonoCode,
                                        color = CamNamColors.Primary,
                                    )
                                }
                            }

                            is LocationOutcome.CellTowerFallback -> {
                                Text(
                                    text = stringResource(R.string.sos_active_location_cell_label),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = CamNamColors.OnSurface,
                                )
                                LtrIsolated {
                                    Text(
                                        text = outcome.toSmsPayload(),
                                        style = CamNamTextStyles.MonoCode,
                                        color = CamNamColors.Primary,
                                    )
                                }
                            }

                            is LocationOutcome.Unavailable -> Text(
                                text = stringResource(R.string.sos_active_location_unavailable),
                                style = MaterialTheme.typography.bodyMedium,
                                color = CamNamColors.OnSurfaceVariant,
                            )
                        }
                    }
                    HorizontalDivider(color = CamNamColors.OutlineVariant)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.sos_active_cap_remaining_label),
                            style = MaterialTheme.typography.bodyMedium,
                            color = CamNamColors.OnSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        LtrIsolated {
                            Text(
                                text = capRemainingFormatted,
                                style = MaterialTheme.typography.titleMedium.tabularNumbers(),
                                color = CamNamColors.OnSurface,
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            ) {
                Button(
                    onClick = viewModel::safeStop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = CamNamSpacing.HeroTriggerLargeMinHeight),
                    shape = CamNamShapes.HeroButton,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CamNamColors.StatusReady,
                        contentColor = CamNamColors.OnPrimary,
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
                    Text(
                        text = stringResource(R.string.sos_active_safe_stop_cta),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Text(
                    text = stringResource(R.string.sos_active_safe_stop_caption),
                    style = MaterialTheme.typography.bodyMedium,
                    color = CamNamColors.OnSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun SummaryRow(
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = CamNamColors.OnSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium.tabularNumbers(),
            color = CamNamColors.OnSurface,
            textAlign = TextAlign.End,
        )
    }
}
