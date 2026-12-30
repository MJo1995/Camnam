package com.camnam.app.ui.onboarding

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.camnam.app.R
import com.camnam.app.ui.theme.CamNamCard
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamShapes
import com.camnam.app.ui.theme.CamNamSpacing
import com.camnam.app.ui.theme.CamNamTextStyles
import com.camnam.app.ui.theme.LtrIsolated
import kotlinx.coroutines.launch

/**
 * `S02` — Offline License Activation (`docs/UI_UX_SPEC.md §3 S02`).
 *
 * Displays the deterministic Crockford Base32 device code with guarded Copy + Snackbar,
 * verifies Ed25519 activation codes locally via [OnboardingLicenseViewModel] on
 * `Dispatchers.Default`, keeps Arabic placeholder/error/Paste icons in ambient RTL direction,
 * allows Basic Mode skip during onboarding, and shows a green verified summary card when activated.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LicenseActivationScreen(
    viewModel: OnboardingLicenseViewModel,
    fromSettings: Boolean,
    showBackButton: Boolean,
    applyTopInset: Boolean = true,
    onBack: () -> Unit,
    onContinue: () -> Unit,
    onSkipBasicMode: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val copiedMessage = stringResource(R.string.license_device_code_copied)
    val deviceCodeClipLabel = stringResource(R.string.license_device_code_label)
    val emptyClipboardMessage = stringResource(R.string.license_clipboard_empty)

    val scaffoldInsets = if (applyTopInset) {
        WindowInsets.safeDrawing
    } else {
        WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
    }
    val topBarInsets = if (applyTopInset) {
        WindowInsets.statusBars.union(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
    } else {
        WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = CamNamColors.SurfaceBase,
        contentWindowInsets = scaffoldInsets,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                windowInsets = topBarInsets,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = CamNamColors.SurfaceContainerHigh,
                    titleContentColor = CamNamColors.OnSurface,
                    navigationIconContentColor = CamNamColors.OnSurface,
                ),
                title = {
                    Text(
                        text = stringResource(R.string.screen_title_license),
                        style = MaterialTheme.typography.titleLarge,
                    )
                },
                navigationIcon = {
                    if (showBackButton) {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = stringResource(R.string.action_back),
                            )
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            val horizontalPadding = if (maxWidth >= CamNamSpacing.AdaptiveRailBreakpoint) {
                CamNamSpacing.Xxl
            } else {
                CamNamSpacing.Lg
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = horizontalPadding, vertical = CamNamSpacing.Lg),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Lg),
            ) {
                // 1. Verification Status Card
                LicenseStatusCard(status = uiState.licenseStatus)

                // 2. Deterministic Device Code Card
                CamNamCard {
                    Text(
                        text = stringResource(R.string.license_device_code_label),
                        style = MaterialTheme.typography.titleMedium,
                        color = CamNamColors.OnSurface,
                    )
                    Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
                    Surface(
                        color = CamNamColors.SurfaceContainerLow,
                        contentColor = CamNamColors.OnSurface,
                        shape = CamNamShapes.MaterialShapes.small,
                        border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.OutlineVariant),
                        tonalElevation = 0.dp,
                        shadowElevation = 0.dp,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = CamNamSpacing.MinTouchTarget)
                                .padding(start = CamNamSpacing.Lg, end = CamNamSpacing.Xs),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (uiState.deviceCode.isBlank()) {
                                Text(
                                    text = stringResource(R.string.license_device_code_loading),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = CamNamColors.OnSurfaceVariant,
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(vertical = CamNamSpacing.Md),
                                )
                            } else {
                                LtrIsolated {
                                    Text(
                                        text = uiState.deviceCode,
                                        style = CamNamTextStyles.MonoCode,
                                        color = CamNamColors.OnSurface,
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(vertical = CamNamSpacing.Md),
                                    )
                                }
                            }
                            IconButton(
                                enabled = uiState.deviceCode.isNotBlank(),
                                onClick = {
                                    val copied = runCatching {
                                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                                            ?: return@runCatching false
                                        clipboard.setPrimaryClip(
                                            ClipData.newPlainText(deviceCodeClipLabel, uiState.deviceCode),
                                        )
                                        true
                                    }.getOrDefault(false)
                                    if (copied) {
                                        scope.launch {
                                            snackbarHostState.currentSnackbarData?.dismiss()
                                            snackbarHostState.showSnackbar(copiedMessage)
                                        }
                                    }
                                },
                                modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentCopy,
                                    contentDescription = stringResource(R.string.action_copy),
                                    tint = if (uiState.deviceCode.isNotBlank()) {
                                        CamNamColors.Primary
                                    } else {
                                        CamNamColors.OnSurfaceDisabled
                                    },
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
                    Text(
                        text = stringResource(R.string.license_device_code_helper),
                        style = MaterialTheme.typography.bodyMedium,
                        color = CamNamColors.OnSurfaceVariant,
                    )
                }

                // 3. Verified Summary OR Activation Input Card
                val activeStatus = uiState.licenseStatus
                if (activeStatus is LicenseUiStatus.Activated) {
                    CamNamCard(
                        containerColor = CamNamColors.StatusReadyContainer,
                        contentColor = CamNamColors.OnStatusReadyContainer,
                        borderColor = CamNamColors.StatusReady,
                    ) {
                        Row(
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.VerifiedUser,
                                contentDescription = null,
                                tint = CamNamColors.StatusReady,
                                modifier = Modifier.size(24.dp),
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                            ) {
                                Text(
                                    text = stringResource(R.string.license_verified_summary_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = CamNamColors.OnStatusReadyContainer,
                                )
                                Text(
                                    text = stringResource(
                                        R.string.license_verified_summary_body,
                                        activeStatus.tierCode,
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = CamNamColors.OnStatusReadyContainer,
                                )
                            }
                        }
                    }
                    Button(
                        onClick = onContinue,
                        shape = CamNamShapes.HeroButton,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = CamNamColors.Primary,
                            contentColor = CamNamColors.OnPrimary,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = CamNamSpacing.PrimaryCtaMinHeight),
                    ) {
                        Text(
                            text = stringResource(R.string.action_continue),
                            style = MaterialTheme.typography.labelLarge,
                            textAlign = TextAlign.Center,
                        )
                    }
                } else {
                    CamNamCard {
                        Text(
                            text = stringResource(R.string.license_input_label),
                            style = MaterialTheme.typography.titleMedium,
                            color = CamNamColors.OnSurface,
                        )
                        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
                        OutlinedTextField(
                            value = uiState.activationInput,
                            onValueChange = viewModel::onActivationInputChanged,
                            enabled = !uiState.isVerifying && !uiState.isLoading,
                            textStyle = CamNamTextStyles.MonoCode.copy(
                                color = CamNamColors.OnSurface,
                                textDirection = TextDirection.Ltr,
                            ),
                            keyboardOptions = KeyboardOptions(
                                autoCorrectEnabled = false,
                                capitalization = KeyboardCapitalization.None,
                            ),
                            placeholder = {
                                Text(
                                    text = stringResource(R.string.license_input_placeholder),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = CamNamColors.OnSurfaceVariant,
                                )
                            },
                            isError = uiState.inputError != null,
                            supportingText = if (uiState.inputError == LicenseInputError.MALFORMED_FORMAT) {
                                {
                                    Text(
                                        text = stringResource(R.string.license_error_malformed),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = CamNamColors.StatusError,
                                    )
                                }
                            } else {
                                null
                            },
                            trailingIcon = {
                                IconButton(
                                    enabled = !uiState.isVerifying && !uiState.isLoading,
                                    onClick = {
                                        val pasted = runCatching {
                                            val clipboard = context.getSystemService(ClipboardManager::class.java)
                                            clipboard?.primaryClip
                                                ?.takeIf { it.itemCount > 0 }
                                                ?.getItemAt(0)
                                                ?.coerceToText(context)
                                                ?.toString()
                                                .orEmpty()
                                        }.getOrDefault("")
                                        if (pasted.isBlank()) {
                                            scope.launch {
                                                snackbarHostState.currentSnackbarData?.dismiss()
                                                snackbarHostState.showSnackbar(emptyClipboardMessage)
                                            }
                                        } else {
                                            viewModel.onPasteActivationCode(pasted)
                                        }
                                    },
                                    modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.ContentPaste,
                                        contentDescription = stringResource(R.string.action_paste),
                                        tint = if (!uiState.isVerifying && !uiState.isLoading) {
                                            CamNamColors.Primary
                                        } else {
                                            CamNamColors.OnSurfaceDisabled
                                        },
                                    )
                                }
                            },
                            minLines = 2,
                            maxLines = 3,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = CamNamColors.Primary,
                                unfocusedBorderColor = CamNamColors.Outline,
                                errorBorderColor = CamNamColors.StatusError,
                                focusedContainerColor = CamNamColors.SurfaceContainerLow,
                                unfocusedContainerColor = CamNamColors.SurfaceContainerLow,
                                errorContainerColor = CamNamColors.SurfaceContainerLow,
                                cursorColor = CamNamColors.Primary,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        if (
                            uiState.inputError == LicenseInputError.SIGNATURE_MISMATCH ||
                            uiState.inputError == LicenseInputError.STORAGE_ERROR
                        ) {
                            Spacer(modifier = Modifier.height(CamNamSpacing.Md))
                            CamNamCard(
                                containerColor = CamNamColors.StatusErrorContainer,
                                contentColor = CamNamColors.OnStatusErrorContainer,
                                borderColor = CamNamColors.StatusError,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.ErrorOutline,
                                        contentDescription = null,
                                        tint = CamNamColors.StatusError,
                                        modifier = Modifier.size(20.dp),
                                    )
                                    Text(
                                        text = stringResource(
                                            if (uiState.inputError == LicenseInputError.STORAGE_ERROR) {
                                                R.string.license_error_storage
                                            } else {
                                                R.string.license_error_signature_mismatch
                                            },
                                        ),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = CamNamColors.OnStatusErrorContainer,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(CamNamSpacing.Lg))
                        Button(
                            onClick = viewModel::verifyOffline,
                            enabled = uiState.activationInput.isNotBlank() &&
                                !uiState.isVerifying &&
                                !uiState.isLoading,
                            shape = CamNamShapes.HeroButton,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = CamNamColors.Primary,
                                contentColor = CamNamColors.OnPrimary,
                                disabledContainerColor = CamNamColors.SurfaceContainerHighest,
                                disabledContentColor = CamNamColors.OnSurfaceDisabled,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = CamNamSpacing.PrimaryCtaMinHeight),
                        ) {
                            if (uiState.isVerifying) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = CamNamColors.OnSurfaceDisabled,
                                )
                                Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
                                Text(
                                    text = stringResource(R.string.license_verifying),
                                    style = MaterialTheme.typography.labelLarge,
                                    textAlign = TextAlign.Center,
                                )
                            } else {
                                Text(
                                    text = stringResource(R.string.license_verify_offline),
                                    style = MaterialTheme.typography.labelLarge,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }

                    if (!fromSettings) {
                        TextButton(
                            onClick = onSkipBasicMode,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = CamNamSpacing.MinTouchTarget),
                        ) {
                            Text(
                                text = stringResource(R.string.license_continue_basic),
                                style = MaterialTheme.typography.labelLarge,
                                color = CamNamColors.Primary,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LicenseStatusCard(status: LicenseUiStatus) {
    val containerColor: Color
    val contentColor: Color
    val borderColor: Color
    val labelRes: Int
    val icon = when (status) {
        LicenseUiStatus.Checking -> {
            containerColor = CamNamColors.SurfaceContainerHigh
            contentColor = CamNamColors.OnSurfaceVariant
            borderColor = CamNamColors.OutlineVariant
            labelRes = R.string.license_status_checking
            Icons.Rounded.Key
        }
        LicenseUiStatus.Unverified -> {
            containerColor = CamNamColors.SurfaceContainerHigh
            contentColor = CamNamColors.OnSurfaceVariant
            borderColor = CamNamColors.OutlineVariant
            labelRes = R.string.license_status_unverified
            Icons.Rounded.Key
        }
        is LicenseUiStatus.Activated -> {
            containerColor = CamNamColors.StatusReadyContainer
            contentColor = CamNamColors.OnStatusReadyContainer
            borderColor = CamNamColors.StatusReady
            labelRes = R.string.license_status_activated
            Icons.Rounded.CheckCircle
        }
        LicenseUiStatus.InvalidSignature -> {
            containerColor = CamNamColors.StatusErrorContainer
            contentColor = CamNamColors.OnStatusErrorContainer
            borderColor = CamNamColors.StatusError
            labelRes = R.string.license_status_invalid
            Icons.Rounded.ErrorOutline
        }
    }

    CamNamCard {
        Surface(
            shape = CamNamShapes.Pill,
            color = containerColor,
            contentColor = contentColor,
            border = BorderStroke(CamNamSpacing.CardBorderWidth, borderColor),
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
            modifier = Modifier.heightIn(min = 32.dp),
        ) {
            Row(
                modifier = Modifier.padding(
                    horizontal = CamNamSpacing.Md,
                    vertical = CamNamSpacing.Xs,
                ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = stringResource(labelRes),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}
