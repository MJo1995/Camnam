package com.camnam.app.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Backspace
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.camnam.app.R
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamSpacing
import com.camnam.app.ui.theme.LtrIsolated
import com.camnam.app.ui.theme.tabularNumbers
import kotlin.math.roundToInt

/**
 * Reusable LTR-isolated 6-dot Vault PIN indicator with horizontal shake + haptic error tick.
 * Shared across `S03` (`VaultPinSetupScreen`), `S05` (`VaultLockGate`), and `ChargerAlarmActivity`.
 * Never leaks entered digit values to accessibility semantics.
 */
@Composable
fun PinDotIndicatorRow(
    enteredLength: Int,
    pinLength: Int = 6,
    isError: Boolean = false,
    shakeTrigger: Int = 0,
    modifier: Modifier = Modifier,
) {
    val offsetX = remember { Animatable(0f) }
    var lastHandledShake by rememberSaveable { mutableIntStateOf(shakeTrigger) }
    val haptic = LocalHapticFeedback.current
    val dotsDescription = stringResource(R.string.pin_dots_content_desc, enteredLength, pinLength)

    LaunchedEffect(shakeTrigger) {
        if (shakeTrigger > lastHandledShake) {
            lastHandledShake = shakeTrigger
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            val offsets = listOf(-14f, 14f, -10f, 10f, -6f, 6f, 0f)
            for (target in offsets) {
                offsetX.animateTo(
                    targetValue = target,
                    animationSpec = tween(durationMillis = 40),
                )
            }
        }
    }

    LtrIsolated {
        Row(
            modifier = modifier
                .offset { IntOffset(offsetX.value.roundToInt(), 0) }
                .semantics(mergeDescendants = true) {
                    contentDescription = dotsDescription
                },
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Lg),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (index in 0 until pinLength) {
                val filled = index < enteredLength
                val fillColor = when {
                    isError && filled -> CamNamColors.StatusError
                    isError -> CamNamColors.StatusErrorContainer
                    filled -> CamNamColors.Primary
                    else -> CamNamColors.SurfaceContainerLow
                }
                val strokeColor = when {
                    isError -> CamNamColors.StatusError
                    filled -> CamNamColors.Primary
                    else -> CamNamColors.Outline
                }
                Box(
                    modifier = Modifier
                        .size(16.dp)
                        .clip(CircleShape)
                        .background(fillColor)
                        .border(width = 1.5.dp, color = strokeColor, shape = CircleShape),
                )
            }
        }
    }
}

/**
 * Reusable custom LTR-forced `3x4` numeric PIN keypad (`64dp` circular keys, zero IME/TextField).
 * Prevents third-party keyboard logging of Vault PIN digits.
 * Shared across `S03`, `S05`, and `ChargerAlarmActivity`.
 */
@Composable
fun CamNamNumericKeypad(
    onDigitClick: (Char) -> Unit,
    onBackspaceClick: () -> Unit,
    enabled: Boolean = true,
    canBackspace: Boolean = true,
    leadingAction: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val rows = remember {
        listOf(
            listOf('1', '2', '3'),
            listOf('4', '5', '6'),
            listOf('7', '8', '9'),
        )
    }

    LtrIsolated {
        Column(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            rows.forEach { digits ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Xl),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    digits.forEach { digit ->
                        KeypadDigitButton(
                            digit = digit,
                            enabled = enabled,
                            onClick = { onDigitClick(digit) },
                        )
                    }
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Xl),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .sizeIn(minWidth = KeypadKeySize, minHeight = KeypadKeySize)
                        .widthIn(max = KeypadKeyMaxSize),
                    contentAlignment = Alignment.Center,
                ) {
                    if (leadingAction != null) {
                        leadingAction()
                    } else {
                        Spacer(modifier = Modifier.size(KeypadKeySize))
                    }
                }

                KeypadDigitButton(
                    digit = '0',
                    enabled = enabled,
                    onClick = { onDigitClick('0') },
                )

                KeypadBackspaceButton(
                    enabled = enabled && canBackspace,
                    onClick = onBackspaceClick,
                )
            }
        }
    }
}

@Composable
private fun KeypadDigitButton(
    digit: Char,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val label = digit.toString()
    val haptic = LocalHapticFeedback.current
    Surface(
        modifier = Modifier
            .sizeIn(minWidth = KeypadKeySize, minHeight = KeypadKeySize)
            .widthIn(max = KeypadKeyMaxSize)
            .aspectRatio(1f)
            .clip(CircleShape)
            .alpha(if (enabled) 1f else 0.38f)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onClick()
                },
            ),
        shape = CircleShape,
        color = CamNamColors.SurfaceContainerHigh,
        contentColor = CamNamColors.OnSurface,
        border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.OutlineVariant),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Box(
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.headlineMedium.tabularNumbers(),
                color = if (enabled) CamNamColors.OnSurface else CamNamColors.OnSurfaceDisabled,
            )
        }
    }
}

@Composable
private fun KeypadBackspaceButton(
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val backspaceDesc = stringResource(R.string.pin_keypad_backspace_desc)
    val haptic = LocalHapticFeedback.current
    Surface(
        modifier = Modifier
            .sizeIn(minWidth = KeypadKeySize, minHeight = KeypadKeySize)
            .widthIn(max = KeypadKeyMaxSize)
            .aspectRatio(1f)
            .clip(CircleShape)
            .alpha(if (enabled) 1f else 0.38f)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onClick()
                },
            ),
        shape = CircleShape,
        color = CamNamColors.SurfaceContainerLow,
        contentColor = CamNamColors.OnSurface,
        border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.OutlineVariant),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Box(
            contentAlignment = Alignment.Center,
        ) {
            // Explicitly non-mirrored inside LtrIsolated so backspace always points toward LTR dot fill origin.
            Icon(
                imageVector = Icons.Rounded.Backspace,
                contentDescription = backspaceDesc,
                tint = if (enabled) CamNamColors.OnSurface else CamNamColors.OnSurfaceDisabled,
            )
        }
    }
}

private val KeypadKeySize = 64.dp
private val KeypadKeyMaxSize = 80.dp
