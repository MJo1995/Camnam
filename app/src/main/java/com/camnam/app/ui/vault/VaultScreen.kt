package com.camnam.app.ui.vault

import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BrokenImage
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.camnam.app.R
import com.camnam.app.data.VaultEntry
import com.camnam.app.data.VaultMediaType
import com.camnam.app.ui.components.CamNamNumericKeypad
import com.camnam.app.ui.components.PinDotIndicatorRow
import com.camnam.app.ui.components.SecureFlagEffect
import com.camnam.app.ui.components.findFragmentActivity
import com.camnam.app.ui.components.rememberVaultBiometricUnlockLauncher
import com.camnam.app.ui.theme.CamNamCard
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamShapes
import com.camnam.app.ui.theme.CamNamSpacing
import com.camnam.app.ui.theme.LtrIsolated
import com.camnam.app.ui.theme.tabularNumbers
import java.util.Locale

/**
 * `S05` — Encrypted Private Vault & `VaultLockGate` (`docs/UI_UX_SPEC.md §3 S05`).
 *
 * Security invariants:
 * - Unconditionally holds reference-counted [SecureFlagEffect] plus `SecureFlagPolicy.SecureOn`
 *   on confirmation dialogs and overflow menus.
 * - Zero nested `systemBars` double-padding (`contentWindowInsets = WindowInsets(0, 0, 0, 0)`).
 * - Biometric prompt registered at composition root via [rememberVaultBiometricUnlockLauncher].
 * - Clears half-entered PIN buffer on `ON_STOP`; deletes partial/aborted SAF documents cleanly.
 * - Completely omits `Intruder Photos` chip and intruder messaging in `play` flavor.
 */
@Composable
fun VaultScreen(
    viewModel: VaultViewModel,
    onOpenMedia: (String) -> Unit,
    onGoToStealthRecord: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SecureFlagEffect(enabled = true)

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val view = LocalView.current
    val context = LocalContext.current
    val activity = view.context.findFragmentActivity() ?: context.findFragmentActivity()
    val snackbarHostState = remember { SnackbarHostState() }

    val biometricLauncher = rememberVaultBiometricUnlockLauncher(
        activity = activity,
        vaultAuthGate = viewModel.vaultAuthGate,
        onResult = viewModel::onBiometricAuthResult,
    )

    val createVideoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("video/mp4"),
    ) { uri ->
        if (uri != null) {
            viewModel.exportCurrentToStream(
                openOutputStream = { context.contentResolver.openOutputStream(uri, "w") },
                onAborted = {
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                },
            )
        } else {
            viewModel.cancelPendingExport()
        }
    }
    val createImageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("image/jpeg"),
    ) { uri ->
        if (uri != null) {
            viewModel.exportCurrentToStream(
                openOutputStream = { context.contentResolver.openOutputStream(uri, "w") },
                onAborted = {
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                },
            )
        } else {
            viewModel.cancelPendingExport()
        }
    }

    var pendingDeleteIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var pendingExportEntries by remember { mutableStateOf<List<VaultEntry>>(emptyList()) }

    val resources = context.resources
    val wipedMessage = stringResource(R.string.vault_wiped_snackbar)
    val exportFailedMessage = stringResource(R.string.vault_export_failed_snackbar)
    val deleteFailedMessage = stringResource(R.string.vault_delete_failed_snackbar)

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        viewModel.onStop()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.onResume()
    }

    LaunchedEffect(uiState.isUnlocked) {
        if (!uiState.isUnlocked) {
            pendingDeleteIds = emptySet()
            pendingExportEntries = emptyList()
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                VaultUiEvent.VaultWiped -> {
                    pendingDeleteIds = emptySet()
                    pendingExportEntries = emptyList()
                    snackbarHostState.showSnackbar(wipedMessage)
                }
                is VaultUiEvent.LaunchSafExport -> {
                    val launched = runCatching {
                        if (event.mimeType == "image/jpeg") {
                            createImageLauncher.launch(event.suggestedName)
                        } else {
                            createVideoLauncher.launch(event.suggestedName)
                        }
                    }.isSuccess
                    if (!launched) {
                        viewModel.notifyExportLaunchFailed()
                    }
                }
                is VaultUiEvent.ExportSuccess -> {
                    val msg = resources.getQuantityString(
                        R.plurals.vault_export_success_snackbar,
                        event.count,
                        event.count,
                    )
                    snackbarHostState.showSnackbar(msg)
                }
                VaultUiEvent.ExportFailed -> {
                    snackbarHostState.showSnackbar(exportFailedMessage)
                }
                VaultUiEvent.DeleteFailed -> {
                    snackbarHostState.showSnackbar(deleteFailedMessage)
                }
            }
        }
    }

    BackHandler(enabled = uiState.isUnlocked && uiState.selectedIds.isNotEmpty()) {
        viewModel.clearSelection()
    }

    val bioPromptTitle = stringResource(R.string.vault_biometric_prompt_title)
    val bioPromptSubtitle = stringResource(R.string.vault_biometric_prompt_subtitle)
    val bioPromptNegative = stringResource(R.string.pin_use_pin_instead)

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = CamNamColors.SurfaceBase,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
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

            if (!uiState.isUnlocked) {
                VaultLockGate(
                    uiState = uiState,
                    horizontalPadding = horizontalPadding,
                    showBiometricButton = uiState.canUseBiometricUnlock && activity != null,
                    onBiometricClick = {
                        biometricLauncher.launch(
                            title = bioPromptTitle,
                            subtitle = bioPromptSubtitle,
                            negativeButtonText = bioPromptNegative,
                        )
                    },
                    onDigit = viewModel::onPinDigit,
                    onBackspace = viewModel::onPinBackspace,
                )
            } else {
                Column(modifier = Modifier.fillMaxSize()) {
                    if (uiState.selectedIds.isNotEmpty()) {
                        VaultBulkActionBar(
                            selectedCount = uiState.selectedIds.size,
                            onClearSelection = viewModel::clearSelection,
                            onExportSelected = {
                                val selected = uiState.filteredEntries.filter { it.id in uiState.selectedIds }
                                if (selected.isNotEmpty()) {
                                    pendingExportEntries = selected
                                }
                            },
                            onDeleteSelected = {
                                pendingDeleteIds = uiState.selectedIds
                            },
                        )
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = horizontalPadding, vertical = CamNamSpacing.Sm),
                        horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
                    ) {
                        uiState.availableFilters.forEach { filter ->
                            val labelRes = when (filter) {
                                VaultMediaFilter.ALL -> R.string.vault_filter_all
                                VaultMediaFilter.VIDEOS -> R.string.vault_filter_videos
                                VaultMediaFilter.INTRUDER_PHOTOS -> R.string.vault_filter_intruder_photos
                            }
                            FilterChip(
                                selected = uiState.selectedFilter == filter,
                                onClick = { viewModel.selectFilter(filter) },
                                modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = CamNamColors.PrimaryContainer,
                                    selectedLabelColor = CamNamColors.OnPrimaryContainer,
                                ),
                                label = { Text(text = stringResource(labelRes)) },
                            )
                        }
                    }

                    if (uiState.indexLoadError) {
                        CamNamCard(
                            modifier = Modifier.padding(horizontal = horizontalPadding, vertical = CamNamSpacing.Sm),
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
                                )
                                Text(
                                    text = stringResource(R.string.vault_error_load_index),
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = viewModel::loadVaultIndex,
                                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                                ) {
                                    Text(
                                        text = stringResource(R.string.action_retry),
                                        color = CamNamColors.OnStatusErrorContainer,
                                    )
                                }
                            }
                        }
                    }

                    if (uiState.isExporting) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = horizontalPadding, vertical = CamNamSpacing.Xs),
                            color = CamNamColors.PrimaryContainer,
                            contentColor = CamNamColors.OnPrimaryContainer,
                            shape = CamNamShapes.MaterialShapes.small,
                        ) {
                            Row(
                                modifier = Modifier.padding(CamNamSpacing.Md),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = CamNamColors.OnPrimaryContainer,
                                )
                                Text(
                                    text = stringResource(R.string.vault_exporting_progress),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }

                    when {
                        uiState.isLoadingIndex && uiState.allVisibleEntries.isEmpty() -> {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(color = CamNamColors.Primary)
                            }
                        }

                        uiState.filteredEntries.isEmpty() -> {
                            VaultEmptyState(
                                supportsDeviceAdmin = uiState.supportsDeviceAdmin,
                                horizontalPadding = horizontalPadding,
                                onGoToStealthRecord = onGoToStealthRecord,
                            )
                        }

                        else -> {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(
                                    horizontal = horizontalPadding,
                                    vertical = CamNamSpacing.Sm,
                                ),
                                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
                            ) {
                                items(
                                    items = uiState.filteredEntries,
                                    key = { it.id },
                                ) { entry ->
                                    val isSelected = entry.id in uiState.selectedIds
                                    val isCorrupted = entry.id in uiState.corruptedEntryIds
                                    VaultMediaCard(
                                        entry = entry,
                                        isSelected = isSelected,
                                        isCorrupted = isCorrupted,
                                        inSelectionMode = uiState.selectedIds.isNotEmpty(),
                                        loadThumbnail = { viewModel.loadThumbnail(entry) },
                                        onClick = {
                                            viewModel.onUserActivity()
                                            if (uiState.selectedIds.isNotEmpty()) {
                                                viewModel.toggleSelection(entry.id)
                                            } else if (!isCorrupted) {
                                                onOpenMedia(entry.id)
                                            }
                                        },
                                        onLongClick = { viewModel.enterMultiSelect(entry.id) },
                                        onMenuOpened = { viewModel.onUserActivity() },
                                        onExportClick = {
                                            viewModel.onUserActivity()
                                            pendingExportEntries = listOf(entry)
                                        },
                                        onDeleteClick = {
                                            viewModel.onUserActivity()
                                            pendingDeleteIds = setOf(entry.id)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (pendingDeleteIds.isNotEmpty()) {
        VaultDeleteConfirmDialog(
            count = pendingDeleteIds.size,
            onDismiss = {
                viewModel.onUserActivity()
                pendingDeleteIds = emptySet()
            },
            onConfirm = {
                val ids = pendingDeleteIds
                pendingDeleteIds = emptySet()
                viewModel.deleteEntries(ids)
            },
        )
    }

    if (pendingExportEntries.isNotEmpty()) {
        VaultExportConfirmDialog(
            count = pendingExportEntries.size,
            onDismiss = {
                viewModel.onUserActivity()
                pendingExportEntries = emptyList()
            },
            onConfirm = {
                val entries = pendingExportEntries
                pendingExportEntries = emptyList()
                viewModel.prepareExport(entries)
            },
        )
    }
}

@Composable
private fun VaultLockGate(
    uiState: VaultUiState,
    horizontalPadding: androidx.compose.ui.unit.Dp,
    showBiometricButton: Boolean,
    onBiometricClick: () -> Unit,
    onDigit: (Char) -> Unit,
    onBackspace: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = horizontalPadding, vertical = CamNamSpacing.Xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Lg),
    ) {
        Icon(
            imageVector = Icons.Rounded.Lock,
            contentDescription = null,
            tint = CamNamColors.Primary,
            modifier = Modifier.size(48.dp),
        )
        Text(
            text = stringResource(R.string.vault_locked_title),
            style = MaterialTheme.typography.headlineMedium,
            color = CamNamColors.OnSurface,
            textAlign = TextAlign.Center,
        )

        if (showBiometricButton) {
            Button(
                onClick = onBiometricClick,
                enabled = !uiState.isVerifyingPin && !uiState.isWipeActive,
                shape = CamNamShapes.HeroButton,
                colors = ButtonDefaults.buttonColors(
                    containerColor = CamNamColors.Primary,
                    contentColor = CamNamColors.OnPrimary,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = CamNamSpacing.PrimaryCtaMinHeight),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Fingerprint,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
                Text(
                    text = stringResource(R.string.vault_unlock_biometric_cta),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }

        PinDotIndicatorRow(
            enteredLength = uiState.enteredPinLength,
            isError = uiState.pinErrorIncorrect || uiState.pinErrorLockedOut,
            shakeTrigger = uiState.shakeTrigger,
        )

        if (uiState.pinErrorLockedOut && uiState.lockoutRemainingSec > 0) {
            VaultInlineAlert(
                text = stringResource(
                    R.string.vault_pin_locked_out,
                    String.format(Locale.US, "%d", uiState.lockoutRemainingSec),
                ),
                tabular = true,
            )
        } else if (uiState.pinErrorIncorrect) {
            VaultInlineAlert(text = stringResource(R.string.vault_pin_incorrect))
        } else if (uiState.biometricError) {
            VaultInlineAlert(text = stringResource(R.string.pin_error_biometric_failed))
        }

        if (uiState.isVerifyingPin) {
            CircularProgressIndicator(
                color = CamNamColors.Primary,
                modifier = Modifier.size(28.dp),
            )
        }

        CamNamNumericKeypad(
            onDigitClick = onDigit,
            onBackspaceClick = onBackspace,
            enabled = !uiState.isVerifyingPin && !uiState.isWipeActive && uiState.lockoutRemainingSec == 0,
            canBackspace = uiState.enteredPinLength > 0,
        )
    }
}

@Composable
private fun VaultInlineAlert(
    text: String,
    tabular: Boolean = false,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = CamNamShapes.Card,
        color = CamNamColors.StatusErrorContainer,
        contentColor = CamNamColors.OnStatusErrorContainer,
        border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.StatusError),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(CamNamSpacing.Md),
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
                text = text,
                style = if (tabular) {
                    MaterialTheme.typography.bodyMedium.tabularNumbers()
                } else {
                    MaterialTheme.typography.bodyMedium
                },
                color = CamNamColors.OnStatusErrorContainer,
            )
        }
    }
}

@Composable
private fun VaultBulkActionBar(
    selectedCount: Int,
    onClearSelection: () -> Unit,
    onExportSelected: () -> Unit,
    onDeleteSelected: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = CamNamColors.SurfaceContainerHigh,
        contentColor = CamNamColors.OnSurface,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = CamNamSpacing.MinTouchTarget)
                .padding(horizontal = CamNamSpacing.Sm, vertical = CamNamSpacing.Xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = onClearSelection,
                modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.action_close),
                )
            }
            Text(
                text = pluralStringResource(R.plurals.plural_selected_items, selectedCount, selectedCount),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = onExportSelected,
                modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Download,
                    contentDescription = stringResource(R.string.action_export),
                )
            }
            IconButton(
                onClick = onDeleteSelected,
                modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Delete,
                    contentDescription = stringResource(R.string.action_delete),
                    tint = CamNamColors.StatusError,
                )
            }
        }
    }
}

@Composable
private fun VaultEmptyState(
    supportsDeviceAdmin: Boolean,
    horizontalPadding: androidx.compose.ui.unit.Dp,
    onGoToStealthRecord: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = horizontalPadding, vertical = CamNamSpacing.Xxxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Rounded.Shield,
            contentDescription = null,
            tint = CamNamColors.OnSurfaceVariant,
            modifier = Modifier.size(64.dp),
        )
        Spacer(modifier = Modifier.height(CamNamSpacing.Lg))
        Text(
            text = stringResource(R.string.vault_empty_title),
            style = MaterialTheme.typography.headlineMedium,
            color = CamNamColors.OnSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(CamNamSpacing.Sm))
        Text(
            text = stringResource(
                if (supportsDeviceAdmin) {
                    R.string.vault_empty_body_direct
                } else {
                    R.string.vault_empty_body_play
                },
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = CamNamColors.OnSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(CamNamSpacing.Xl))
        FilledTonalButton(
            onClick = onGoToStealthRecord,
            shape = CamNamShapes.HeroButton,
            modifier = Modifier.heightIn(min = CamNamSpacing.PrimaryCtaMinHeight),
        ) {
            Icon(
                imageVector = Icons.Rounded.Videocam,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(CamNamSpacing.Sm))
            Text(
                text = stringResource(R.string.vault_empty_cta_record),
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun VaultMediaCard(
    entry: VaultEntry,
    isSelected: Boolean,
    isCorrupted: Boolean,
    inSelectionMode: Boolean,
    loadThumbnail: suspend () -> VaultBitmapResult,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onMenuOpened: () -> Unit,
    onExportClick: () -> Unit,
    onDeleteClick: () -> Unit,
) {
    var thumbState by remember(entry.id) { mutableStateOf<VaultBitmapResult?>(null) }
    var menuExpanded by remember { mutableStateOf(false) }

    LaunchedEffect(entry.id) {
        thumbState = loadThumbnail()
    }

    val borderColor = when {
        isCorrupted -> CamNamColors.StatusError
        isSelected -> CamNamColors.Primary
        else -> CamNamColors.OutlineVariant
    }
    val containerColor = when {
        isCorrupted -> CamNamColors.StatusErrorContainer
        isSelected -> CamNamColors.PrimaryContainer
        else -> CamNamColors.SurfaceContainer
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(CamNamShapes.Card)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        shape = CamNamShapes.Card,
        color = containerColor,
        contentColor = CamNamColors.OnSurface,
        border = BorderStroke(CamNamSpacing.CardBorderWidth, borderColor),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(CamNamSpacing.Md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
        ) {
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(CamNamShapes.MaterialShapes.small)
                    .background(CamNamColors.SurfaceContainerLow),
                contentAlignment = Alignment.Center,
            ) {
                val loaded = thumbState as? VaultBitmapResult.Loaded
                when {
                    isCorrupted || thumbState is VaultBitmapResult.DecryptError -> {
                        Icon(
                            imageVector = Icons.Rounded.BrokenImage,
                            contentDescription = null,
                            tint = CamNamColors.StatusError,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                    loaded != null -> {
                        Image(
                            bitmap = loaded.bitmap.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    else -> {
                        Icon(
                            imageVector = if (entry.mediaType == VaultMediaType.VIDEO) {
                                Icons.Rounded.Videocam
                            } else {
                                Icons.Rounded.CameraAlt
                            },
                            contentDescription = null,
                            tint = CamNamColors.OnSurfaceVariant,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                }

                if (!isCorrupted) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(4.dp)
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(CamNamColors.SurfaceBase.copy(alpha = 0.8f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (entry.mediaType == VaultMediaType.VIDEO) {
                                Icons.Rounded.PlayArrow
                            } else {
                                Icons.Rounded.CameraAlt
                            },
                            contentDescription = null,
                            tint = CamNamColors.OnSurface,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }

                if (isSelected) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(4.dp)
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(CamNamColors.SurfaceBase),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = CamNamColors.Primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
            ) {
                LtrIsolated {
                    Text(
                        text = VaultPolicy.formatTimestampLtr(entry.createdAtEpochMs),
                        style = MaterialTheme.typography.titleMedium.tabularNumbers(),
                        color = CamNamColors.OnSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (isCorrupted) {
                    Text(
                        text = stringResource(R.string.vault_item_decrypt_error),
                        style = MaterialTheme.typography.bodyMedium,
                        color = CamNamColors.OnStatusErrorContainer,
                    )
                    TextButton(
                        onClick = onDeleteClick,
                        modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    ) {
                        Text(
                            text = stringResource(R.string.action_delete),
                            color = CamNamColors.OnStatusErrorContainer,
                        )
                    }
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        if (entry.mediaType == VaultMediaType.VIDEO) {
                            LtrIsolated {
                                Text(
                                    text = VaultPolicy.formatDuration(entry.durationMs),
                                    style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                                    color = CamNamColors.OnSurfaceVariant,
                                )
                            }
                        } else {
                            Text(
                                text = stringResource(R.string.vault_item_intruder_photo),
                                style = MaterialTheme.typography.labelMedium,
                                color = CamNamColors.OnSurfaceVariant,
                            )
                        }
                        Text(
                            text = "•",
                            style = MaterialTheme.typography.labelMedium,
                            color = CamNamColors.OnSurfaceVariant,
                        )
                        LtrIsolated {
                            Text(
                                text = VaultPolicy.formatFileSize(entry.sizeBytes),
                                style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                                color = CamNamColors.OnSurfaceVariant,
                            )
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                        verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
                    ) {
                        val lensLabel = when {
                            entry.lensFacing.equals("FRONT", ignoreCase = true) ->
                                R.string.record_lens_front
                            entry.lensFacing.equals("BACK", ignoreCase = true) ->
                                R.string.record_lens_rear
                            else -> R.string.vault_lens_unknown
                        }
                        Surface(
                            shape = CamNamShapes.Pill,
                            color = CamNamColors.SurfaceContainerHighest,
                            contentColor = CamNamColors.OnSurfaceVariant,
                        ) {
                            Text(
                                text = stringResource(lensLabel),
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(
                                    horizontal = CamNamSpacing.Sm,
                                    vertical = 2.dp,
                                ),
                            )
                        }

                        if (entry.recovered) {
                            Surface(
                                shape = CamNamShapes.Pill,
                                color = CamNamColors.SimulationContainer,
                                contentColor = CamNamColors.OnSimulationContainer,
                            ) {
                                Text(
                                    text = stringResource(R.string.vault_badge_recovered),
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(
                                        horizontal = CamNamSpacing.Sm,
                                        vertical = 2.dp,
                                    ),
                                )
                            }
                        }
                    }
                }
            }

            if (!inSelectionMode && !isCorrupted) {
                Box {
                    IconButton(
                        onClick = {
                            onMenuOpened()
                            menuExpanded = true
                        },
                        modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MoreVert,
                            contentDescription = stringResource(R.string.vault_menu_more_desc),
                            tint = CamNamColors.OnSurfaceVariant,
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                        containerColor = CamNamColors.SurfaceContainerHigh,
                        properties = PopupProperties(securePolicy = SecureFlagPolicy.SecureOn),
                    ) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(
                                        if (entry.mediaType == VaultMediaType.VIDEO) {
                                            R.string.vault_action_play
                                        } else {
                                            R.string.vault_action_view
                                        },
                                    ),
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onClick()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(text = stringResource(R.string.vault_action_export_unencrypted)) },
                            onClick = {
                                menuExpanded = false
                                onExportClick()
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.action_delete),
                                    color = CamNamColors.StatusError,
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onDeleteClick()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun VaultDeleteConfirmDialog(
    count: Int,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        containerColor = CamNamColors.SurfaceContainerHigh,
        title = {
            SecureFlagEffect(enabled = true)
            Text(text = stringResource(R.string.vault_delete_dialog_title))
        },
        text = {
            Text(
                text = pluralStringResource(R.plurals.vault_delete_dialog_body, count, count),
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
            ) {
                Text(
                    text = stringResource(R.string.action_delete),
                    color = CamNamColors.StatusError,
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
            ) {
                Text(text = stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
internal fun VaultExportConfirmDialog(
    count: Int,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        containerColor = CamNamColors.SurfaceContainerHigh,
        icon = {
            SecureFlagEffect(enabled = true)
            Icon(
                imageVector = Icons.Rounded.Warning,
                contentDescription = null,
                tint = CamNamColors.SimulationAmber,
            )
        },
        title = { Text(text = stringResource(R.string.vault_export_dialog_title)) },
        text = {
            Text(
                text = pluralStringResource(R.plurals.vault_export_dialog_body, count, count),
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
            ) {
                Text(
                    text = stringResource(R.string.vault_export_dialog_confirm),
                    color = CamNamColors.SimulationAmber,
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
            ) {
                Text(text = stringResource(R.string.action_cancel))
            }
        },
    )
}
