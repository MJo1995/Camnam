package com.camnam.app.direct.admin

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.camnam.app.R
import com.camnam.app.compat.CompatLayer
import com.camnam.app.compat.LocaleCompat
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.gateway.CallDispatchGateway
import com.camnam.app.gateway.CallDispatchResult
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamShapes
import com.camnam.app.ui.theme.CamNamSpacing
import com.camnam.app.ui.theme.CamNamTextStyles
import com.camnam.app.ui.theme.CamNamTheme
import com.camnam.app.ui.theme.LtrIsolated
import com.camnam.app.ui.theme.tabularNumbers
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.launch

/**
 * Direct-flavor Lock-Screen Recovery Overlay (`UI_UX_SPEC.md §4.1`, `src/direct` ONLY).
 *
 * Security & OS invariants:
 * - Renders over the lock screen (`setShowWhenLocked(true)`, `setTurnScreenOn(true)`), blocks
 *   screenshots/Recents preview (`FLAG_SECURE`), and NEVER calls `requestDismissKeyguard`.
 * - NEVER exposes a dialpad, app navigation, or other contacts: strictly calls ONLY the single
 *   sanitized `recoveryContact` via [CallDispatchGateway.placeEmergencyCall] with
 *   `isUserInitiatedTap = false` and `enableSpeakerphone = false` (respecting Safe Simulation).
 * - Intercepts Back via `BackHandler(true) {}`.
 * - Automatically cancels the FSI notification and calls `finishAndRemoveTask()` whenever
 *   [SafetyCoordinator] leaves `AntiTheftLockMessage`, [AndroidRecoveryLockLauncher.dismissSignal]
 *   fires, or the user unlocks the device (`ACTION_USER_PRESENT` dispatches `UiSafeStop`).
 */
@AndroidEntryPoint
class RecoveryLockActivity : ComponentActivity() {

    @Inject
    lateinit var safetyCoordinator: SafetyCoordinator

    @Inject
    lateinit var callDispatchGateway: CallDispatchGateway

    @Inject
    lateinit var recoveryLockLauncher: AndroidRecoveryLockLauncher

    private var intentRecoveryContact by mutableStateOf("")
    private var isPlacingCall by mutableStateOf(false)
    private var callStatusMessageRes by mutableStateOf<Int?>(null)
    private var userPresentReceiver: BroadcastReceiver? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleCompat.wrapContextForLocale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)

        extractIntentExtras(intent)
        registerUnlockDismissReceiver()
        observeDismissTriggers()

        setContent {
            CamNamTheme {
                val snapshot by safetyCoordinator.snapshot.collectAsStateWithLifecycle()
                val displayedContact = RecoveryLockPolicy.resolveDisplayedContact(
                    intentContact = intentRecoveryContact,
                    state = snapshot.state,
                )

                RecoveryLockScreen(
                    recoveryContact = displayedContact,
                    isPlacingCall = isPlacingCall,
                    callStatusMessageRes = callStatusMessageRes,
                    onCallOwnerClick = { placeRecoveryCall(displayedContact) },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractIntentExtras(intent)
        callStatusMessageRes = null
    }

    override fun onDestroy() {
        userPresentReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        userPresentReceiver = null
        super.onDestroy()
    }

    private fun extractIntentExtras(source: Intent?) {
        val rawContact = source?.getStringExtra(EXTRA_RECOVERY_CONTACT)
            ?.takeIf { it.isNotBlank() }
            ?: source?.getStringExtra(EXTRA_RECOVERY_MESSAGE)
            ?: ""
        intentRecoveryContact = rawContact.trim()
    }

    private fun registerUnlockDismissReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != Intent.ACTION_USER_PRESENT) return
                if (RecoveryLockPolicy.shouldDispatchSafeStopOnUnlock(safetyCoordinator.snapshot.value.state)) {
                    safetyCoordinator.dispatch(
                        SafetyEvent.UiSafeStop(elapsedMs = SystemClock.elapsedRealtime()),
                    )
                }
                dismissOverlayCleanly()
            }
        }
        CompatLayer.registerDynamicReceiver(
            context = this,
            receiver = receiver,
            filter = IntentFilter(Intent.ACTION_USER_PRESENT),
            exported = true,
        )
        userPresentReceiver = receiver
    }

    private fun observeDismissTriggers() {
        lifecycleScope.launch {
            safetyCoordinator.snapshot.collect { snapshot ->
                if (RecoveryLockPolicy.shouldDismissForState(snapshot.state)) {
                    dismissOverlayCleanly()
                }
            }
        }
        lifecycleScope.launch {
            recoveryLockLauncher.dismissSignal.collect {
                dismissOverlayCleanly()
            }
        }
    }

    private fun placeRecoveryCall(rawContact: String) {
        if (isPlacingCall) return
        val sanitized = RecoveryLockPolicy.sanitizeRecoveryContact(rawContact)
        if (sanitized.isEmpty()) return

        isPlacingCall = true
        callStatusMessageRes = null
        lifecycleScope.launch {
            try {
                // Strictly isUserInitiatedTap = false so missing CALL_PHONE NEVER opens the dialpad,
                // and enableSpeakerphone = false per lock-screen recovery spec.
                val result = callDispatchGateway.placeEmergencyCall(
                    phoneNumber = sanitized,
                    isUserInitiatedTap = false,
                    enableSpeakerphone = false,
                )
                callStatusMessageRes = when (result) {
                    CallDispatchResult.Initiated -> R.string.recovery_lock_call_initiated
                    CallDispatchResult.Simulated -> R.string.recovery_lock_call_simulated
                    CallDispatchResult.DialerOpened,
                    CallDispatchResult.UnsupportedInFlavor,
                    is CallDispatchResult.Failed,
                    -> R.string.recovery_lock_call_unavailable
                }
            } finally {
                isPlacingCall = false
            }
        }
    }

    private fun dismissOverlayCleanly() {
        NotificationCompatExt.cancelNotification(
            context = this,
            notificationId = NotificationCompatExt.NotificationIds.RECOVERY_LOCK_FSI,
        )
        if (!isFinishing && !isDestroyed) {
            finishAndRemoveTask()
        }
    }

    companion object {
        const val EXTRA_RECOVERY_CONTACT = "extra_recovery_contact"
        const val EXTRA_RECOVERY_MESSAGE = "extra_recovery_message"
    }
}

@Composable
private fun RecoveryLockScreen(
    recoveryContact: String,
    isPlacingCall: Boolean,
    callStatusMessageRes: Int?,
    onCallOwnerClick: () -> Unit,
) {
    // Intercept Predictive Back so the lock-screen recovery notice cannot be bypassed.
    BackHandler(enabled = true) {}

    val canCall = RecoveryLockPolicy.canPlaceRecoveryCall(recoveryContact)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(CamNamColors.SurfaceBase)
            .windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 520.dp)
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Lg, Alignment.CenterVertically),
        ) {
            Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = null,
                tint = CamNamColors.SosCrimsonBright,
                modifier = Modifier.size(64.dp),
            )

            Text(
                text = stringResource(R.string.recovery_lock_title),
                style = MaterialTheme.typography.headlineMedium,
                color = CamNamColors.OnSurface,
                textAlign = TextAlign.Center,
            )

            Text(
                text = stringResource(R.string.recovery_lock_notice),
                style = MaterialTheme.typography.bodyLarge,
                color = CamNamColors.OnSurfaceVariant,
                textAlign = TextAlign.Center,
            )

            if (recoveryContact.isNotBlank()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = CamNamShapes.Card,
                    color = CamNamColors.SurfaceContainerHigh,
                    border = BorderStroke(CamNamSpacing.CardBorderWidth, CamNamColors.OutlineVariant),
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = CamNamSpacing.Xl, vertical = CamNamSpacing.Xl),
                        contentAlignment = Alignment.Center,
                    ) {
                        LtrIsolated {
                            Text(
                                text = recoveryContact,
                                style = CamNamTextStyles.MonoCode.copy(
                                    fontSize = 28.sp,
                                    lineHeight = 36.sp,
                                    fontWeight = FontWeight.Bold,
                                ).tabularNumbers(),
                                color = CamNamColors.OnSurface,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(CamNamSpacing.Sm))

            Button(
                onClick = onCallOwnerClick,
                enabled = canCall && !isPlacingCall,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp),
                shape = CamNamShapes.Card,
                colors = ButtonDefaults.buttonColors(
                    containerColor = CamNamColors.Primary,
                    contentColor = CamNamColors.OnPrimary,
                ),
            ) {
                if (isPlacingCall) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(22.dp),
                        color = CamNamColors.OnPrimary,
                        strokeWidth = 2.5.dp,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Call,
                        contentDescription = null,
                        modifier = Modifier
                            .padding(end = CamNamSpacing.Sm)
                            .size(22.dp),
                    )
                    Text(
                        text = stringResource(R.string.recovery_lock_call_owner_cta),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }

            if (callStatusMessageRes != null) {
                Text(
                    text = stringResource(callStatusMessageRes),
                    style = MaterialTheme.typography.bodyMedium,
                    color = CamNamColors.OnSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
