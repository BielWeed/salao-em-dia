package com.barberflow.app.update

import android.os.SystemClock
import android.util.Log
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.barberflow.app.BuildConfig
import com.barberflow.app.instalacao.GuiaButtonShape
import com.barberflow.app.instalacao.GuiaCardShape
import com.barberflow.app.instalacao.GuiaPrimaryStepButton
import com.barberflow.app.instalacao.InstalacaoCard
import com.barberflow.app.messaging.rememberEnableAlerts
import com.barberflow.app.ui.tryAcquireTapWindow
import com.barberflow.app.ui.theme.BarberColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

@Composable
fun UpdatePanel() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val state by UpdateRuntime.state.collectAsState()
    var updateAlertsEnabled by remember(context) {
        mutableStateOf(true)
    }
    var alertsSettingsUnavailable by remember(context) {
        mutableStateOf(false)
    }
    val alertsTapGuard = remember { AtomicLong(-1L) }
    LaunchedEffect(context) {
        val enabled = withContext(Dispatchers.IO) {
            UpdateNotification.areAlertsEnabled(context)
        }
        updateAlertsEnabled = enabled
        if (enabled) alertsSettingsUnavailable = false
    }
    val enableAlerts = rememberEnableAlerts(
        onOpenSettingsFailed = { alertsSettingsUnavailable = true },
        onAnswered = {
            scope.launch {
                val enabled = withContext(Dispatchers.IO) {
                    UpdateNotification.areAlertsEnabled(context)
                }
                updateAlertsEnabled = enabled
                if (enabled) alertsSettingsUnavailable = false
            }
        },
    )

    LaunchedEffect(Unit) {
        try {
            UpdateRuntime.runStartupTasks(context)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // Checagem automática nunca trava a tela nem exibe erro de rede.
            Log.w("UpdatePanel", "checagem automática de atualização no painel falhou: ${error.javaClass.simpleName}")
        }
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    val resumeEpoch = UpdateRuntime.markPanelResumed()
                    scope.launch {
                        val enabled = withContext(Dispatchers.IO) {
                            UpdateNotification.areAlertsEnabled(context)
                        }
                        updateAlertsEnabled = enabled
                        if (enabled) alertsSettingsUnavailable = false
                    }
                    scope.launch {
                        UpdateRuntime.onResumeInUpdatePanelFromUi(context, resumeEpoch)
                    }
                }
                Lifecycle.Event.ON_PAUSE -> UpdateRuntime.onPauseInUpdatePanel()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            UpdateRuntime.onPauseInUpdatePanel()
        }
    }

    val presentation = remember(state) {
        presentUpdateState(state = state, installedVersionName = BuildConfig.VERSION_NAME)
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        UpdateVersionCard(
            presentation = presentation,
            statusLiveRegion = statusLiveRegion(state),
            showAlertsOffNotice = showUpdateAlertsOffNotice(updateAlertsEnabled),
            alertsSettingsUnavailable = alertsSettingsUnavailable,
            onEnableAlerts = {
                if (tryAcquireTapWindow(alertsTapGuard, SystemClock.elapsedRealtime())) {
                    alertsSettingsUnavailable = false
                    enableAlerts()
                }
            },
        )

        val installAction = presentation.installAction
        if (installAction != null) {
            UpdateInstallCard(
                action = installAction,
                onActionClick = {
                    when (installAction.kind) {
                        UpdateActionKind.START_UPDATE -> {
                            val available = state as? UpdateCheckState.Available ?: return@UpdateInstallCard
                            UpdateRuntime.startUpdateIfShownFromUi(context, available.update)
                        }
                        UpdateActionKind.OPEN_PERMISSION -> {
                            // Mantém `scope` da composição: precisa do Context da Activity (sem NEW_TASK)
                            // e do cancelamento ao sair/girar para fazer rollback sem vazar Activity no workScope.
                            scope.launch {
                                UpdateRuntime.openPermissionSettingsFromUi(context)
                            }
                        }
                    }
                },
            )
        }

        if (presentation.showCheckButton) {
            OutlinedButton(
                onClick = {
                    // Mantém `scope` da composição: em AwaitingConfirmation lança a Intent pela Activity
                    // e depende do cancelamento para restaurar pendingConfirmIntent (sem reter Activity no workScope).
                    scope.launch {
                        UpdateRuntime.onSecondaryActionFromUi(context)
                    }
                },
                enabled = presentation.checkButtonEnabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp),
                shape = GuiaButtonShape,
                border = BorderStroke(
                    width = 1.dp,
                    color = if (presentation.checkButtonEnabled) {
                        MaterialTheme.colorScheme.outline
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    },
                ),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
            ) {
                Text(
                    text = presentation.checkButtonLabel,
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                )
            }
        }

        if (presentation.showPrivacyNote) {
            Text(
                text = UPDATE_PRIVACY_NOTE,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun UpdateVersionCard(
    presentation: UpdatePresentation,
    statusLiveRegion: LiveRegionMode?,
    showAlertsOffNotice: Boolean,
    alertsSettingsUnavailable: Boolean,
    onEnableAlerts: () -> Unit,
) {
    val dotColor = statusDotColor(presentation.statusTone)
    val textColor = statusTextColor(presentation.statusTone)
    val textWeight = when (presentation.statusTone) {
        UpdateStatusTone.ORANGE -> FontWeight.SemiBold
        UpdateStatusTone.GREEN, UpdateStatusTone.RED -> FontWeight.Medium
        UpdateStatusTone.GRAY -> FontWeight.Normal
    }

    InstalacaoCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Versão do app",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = presentation.versionLabel,
                    style = MaterialTheme.typography.displayMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            HorizontalDivider(
                thickness = 1.dp,
                color = MaterialTheme.colorScheme.surfaceVariant,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
            ) {
                Box(
                    modifier = Modifier
                        .padding(top = 5.dp)
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = presentation.statusMessage,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = textWeight),
                    color = textColor,
                    modifier = Modifier
                        .weight(1f)
                        .let { base ->
                            if (statusLiveRegion != null) {
                                base.semantics { liveRegion = statusLiveRegion }
                            } else {
                                base
                            }
                        },
                )
            }

            if (presentation.isChecking) {
                val fraction = presentation.progressFraction
                val indicatorModifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(4.dp))
                if (fraction != null) {
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = indicatorModifier,
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = indicatorModifier,
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    )
                }
            }

            if (showAlertsOffNotice) {
                HorizontalDivider(
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                )
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = UPDATE_ALERTS_OFF_TEXT,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (alertsSettingsUnavailable) {
                        Text(
                            text = UPDATE_ALERTS_SETTINGS_UNAVAILABLE_TEXT,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier
                                .padding(top = 6.dp)
                                .semantics { liveRegion = LiveRegionMode.Assertive },
                        )
                    }
                    TextButton(
                        onClick = onEnableAlerts,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = UPDATE_ALERTS_ACTION_LABEL,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun UpdateInstallCard(
    action: UpdateInstallAction,
    onActionClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = GuiaCardShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary),
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = action.title,
                    fontSize = 17.sp,
                    lineHeight = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = action.hint,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            GuiaPrimaryStepButton(
                label = action.buttonLabel,
                onClick = onActionClick,
            )
        }
    }
}

@Composable
private fun statusDotColor(tone: UpdateStatusTone): Color = when (tone) {
    UpdateStatusTone.GRAY -> MaterialTheme.colorScheme.outline
    UpdateStatusTone.GREEN -> BarberColors.Ok
    UpdateStatusTone.ORANGE -> MaterialTheme.colorScheme.primary
    UpdateStatusTone.RED -> MaterialTheme.colorScheme.error
}

@Composable
private fun statusTextColor(tone: UpdateStatusTone): Color = when (tone) {
    UpdateStatusTone.GRAY -> MaterialTheme.colorScheme.onSurfaceVariant
    UpdateStatusTone.GREEN -> BarberColors.OkText
    UpdateStatusTone.ORANGE -> MaterialTheme.colorScheme.onPrimaryContainer
    UpdateStatusTone.RED -> MaterialTheme.colorScheme.error
}

private fun statusLiveRegion(state: UpdateCheckState): LiveRegionMode? = when (state) {
    is UpdateCheckState.Failed,
    is UpdateCheckState.InstallFailed,
    -> LiveRegionMode.Assertive

    is UpdateCheckState.NeedsPermission ->
        if (state.permissionStillDenied) LiveRegionMode.Assertive else LiveRegionMode.Polite

    UpdateCheckState.UpToDate,
    is UpdateCheckState.Available,
    is UpdateCheckState.AwaitingConfirmation,
    is UpdateCheckState.Installed,
    -> LiveRegionMode.Polite

    UpdateCheckState.NotConfigured,
    UpdateCheckState.Idle,
    UpdateCheckState.Checking,
    is UpdateCheckState.Preparing,
    is UpdateCheckState.Downloading,
    is UpdateCheckState.Verifying,
    -> null
}

/** Na Play não existe aviso de versão nova (quem atualiza é a loja): não oferecer "Ligar avisos" nessa tela. */
internal fun showUpdateAlertsOffNotice(
    alertsEnabled: Boolean,
    selfUpdateEnabled: Boolean = BuildConfig.SELF_UPDATE_ENABLED,
): Boolean = !alertsEnabled && selfUpdateEnabled
