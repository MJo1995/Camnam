package com.camnam.app.ui.sos

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.camnam.app.R
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamShapes
import com.camnam.app.ui.theme.CamNamSpacing
import com.camnam.app.ui.theme.LtrIsolated
import com.camnam.app.ui.theme.tabularNumbers

/**
 * Full-screen `S06` SOS Countdown modal (`docs/UI_UX_SPEC.md §3 S06`, `src/direct` ONLY).
 */
@Composable
fun SosCountdownScreen(
    viewModel: SosViewModel,
    applyTopInset: Boolean,
    onNavigateAway: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    BackHandler {
        onNavigateAway()
    }

    LaunchedEffect(uiState.safetyState) {
        if (uiState.safetyState !is SafetyState.SosCountdown &&
            uiState.safetyState !is SafetyState.SosActive
        ) {
            onDismiss()
        }
    }

    val countdown = uiState.safetyState as? SafetyState.SosCountdown
    val remainingSec = countdown?.remainingSeconds ?: 0
    val totalSec = (countdown?.totalSeconds ?: 1).coerceAtLeast(1)
    val progress = (remainingSec.toFloat() / totalSec.toFloat()).coerceIn(0f, 1f)

    val containerInsets = if (applyTopInset) {
        WindowInsets.statusBars
            .union(WindowInsets.navigationBars)
            .union(WindowInsets.displayCutout)
    } else {
        WindowInsets.navigationBars
            .union(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(CamNamColors.SosContainer)
            .windowInsetsPadding(containerInsets),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = CamNamSpacing.Xxl, vertical = CamNamSpacing.Xxl),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                modifier = Modifier.size(192.dp),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxSize(),
                    color = CamNamColors.SosCrimsonBright,
                    trackColor = CamNamColors.SosCrimson.copy(alpha = 0.28f),
                    strokeWidth = 10.dp,
                )
                LtrIsolated {
                    Text(
                        text = remainingSec.toString(),
                        style = MaterialTheme.typography.displayLarge.tabularNumbers(),
                        color = CamNamColors.OnSosContainer,
                    )
                }
            }

            Spacer(modifier = Modifier.height(CamNamSpacing.Xxl))

            Text(
                text = stringResource(R.string.screen_title_sos_countdown),
                style = MaterialTheme.typography.headlineMedium,
                color = CamNamColors.OnSosContainer,
                textAlign = TextAlign.Center,
            )

            Spacer(modifier = Modifier.height(CamNamSpacing.Sm))

            Text(
                text = stringResource(R.string.sos_countdown_subtitle),
                style = MaterialTheme.typography.bodyLarge,
                color = CamNamColors.OnSosContainer.copy(alpha = 0.9f),
                textAlign = TextAlign.Center,
            )

            if (uiState.safeSimulationEnabled) {
                Spacer(modifier = Modifier.height(CamNamSpacing.Lg))
                Surface(
                    shape = CamNamShapes.Pill,
                    color = CamNamColors.SimulationContainer,
                    contentColor = CamNamColors.OnSimulationContainer,
                    border = BorderStroke(
                        CamNamSpacing.CardBorderWidth,
                        CamNamColors.SimulationAmber,
                    ),
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Text(
                        text = stringResource(R.string.sos_countdown_sim_note),
                        style = MaterialTheme.typography.labelLarge,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(
                            horizontal = CamNamSpacing.Lg,
                            vertical = CamNamSpacing.Sm,
                        ),
                    )
                }
            }

            Spacer(modifier = Modifier.height(CamNamSpacing.Xxxl))

            Button(
                onClick = viewModel::cancelSosCountdown,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = CamNamSpacing.HeroTriggerLargeMinHeight),
                shape = CamNamShapes.HeroButton,
                colors = ButtonDefaults.buttonColors(
                    containerColor = CamNamColors.SurfaceContainerHighest,
                    contentColor = CamNamColors.OnSurface,
                ),
            ) {
                Text(
                    text = stringResource(R.string.sos_countdown_cancel_cta),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
            }

            Spacer(modifier = Modifier.height(CamNamSpacing.Md))

            TextButton(
                onClick = viewModel::sendSosImmediately,
                modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
            ) {
                Text(
                    text = stringResource(R.string.sos_countdown_send_now_cta),
                    style = MaterialTheme.typography.labelLarge,
                    color = CamNamColors.OnSosContainer,
                )
            }
        }
    }
}
