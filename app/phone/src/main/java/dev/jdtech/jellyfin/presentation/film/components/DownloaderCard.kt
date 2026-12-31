package dev.jdtech.jellyfin.presentation.film.components

import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.core.presentation.downloader.DownloaderState
import dev.jdtech.jellyfin.models.UiText
import dev.jdtech.jellyfin.presentation.theme.FindroidTheme
import dev.jdtech.jellyfin.presentation.theme.spacings
import kotlin.math.roundToInt

@Composable
fun DownloaderCard(state: DownloaderState, onCancelClick: () -> Unit, onRetryClick: (() -> Unit)?) {
    val context = LocalContext.current
    val animatedProgress by
        animateFloatAsState(
            targetValue = state.progress ?: 0f,
            animationSpec = ProgressIndicatorDefaults.ProgressAnimationSpec,
        )
    val failed = state.status == DownloadManager.STATUS_FAILED
    val color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    val statusText =
        when {
            state.preparing -> CoreR.string.preparing_download
            state.status == DownloadManager.STATUS_PENDING -> CoreR.string.download_pending
            state.status == DownloadManager.STATUS_PAUSED ->
                when (state.reason) {
                    DownloadManager.PAUSED_QUEUED_FOR_WIFI -> CoreR.string.download_waiting_wifi
                    DownloadManager.PAUSED_WAITING_FOR_NETWORK ->
                        CoreR.string.download_waiting_network
                    DownloadManager.PAUSED_WAITING_TO_RETRY -> CoreR.string.download_waiting_retry
                    else -> CoreR.string.download_paused
                }
            failed -> CoreR.string.download_failed
            else -> CoreR.string.download_downloading
        }

    OutlinedCard {
        Row(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacings.medium),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.small),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.small),
                ) {
                    Text(
                        text = stringResource(statusText),
                        color = color,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f),
                    )
                    if (state.progress != null) {
                        Text(
                            text = "${(animatedProgress * 100).roundToInt()}%",
                            color = color,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
                Spacer(Modifier.height(MaterialTheme.spacings.small))
                if (state.progress != null) {
                    LinearProgressIndicator(
                        progress = { animatedProgress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else if (
                    state.preparing ||
                        state.status == DownloadManager.STATUS_RUNNING ||
                        state.status == DownloadManager.STATUS_PENDING
                ) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                state.errorText?.let {
                    Text(
                        text = it.asString(),
                        color = color,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                val waitingForWifi =
                    state.status == DownloadManager.STATUS_PAUSED &&
                        state.reason == DownloadManager.PAUSED_QUEUED_FOR_WIFI
                val waitingForNetwork =
                    state.status == DownloadManager.STATUS_PAUSED &&
                        state.reason == DownloadManager.PAUSED_WAITING_FOR_NETWORK
                if (waitingForWifi)
                    Text(
                        stringResource(CoreR.string.download_mobile_limit_hint),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                else if (
                    state.status == DownloadManager.STATUS_PENDING ||
                        (state.status == DownloadManager.STATUS_PAUSED &&
                            state.reason == DownloadManager.PAUSED_UNKNOWN)
                ) {
                    Text(
                        stringResource(CoreR.string.download_notification_hint),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (waitingForWifi || waitingForNetwork) {
                    TextButton(onClick = { openNetworkSettings(context) }) {
                        Text(stringResource(CoreR.string.download_network_settings))
                    }
                }
            }
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                if (failed && onRetryClick != null) {
                    FilledTonalIconButton(onClick = onRetryClick) {
                        Icon(
                            painterResource(CoreR.drawable.ic_rotate_ccw),
                            stringResource(CoreR.string.retry),
                        )
                    }
                }
                if (state.preparing || state.isActive || failed) {
                    FilledTonalIconButton(onClick = onCancelClick) {
                        Icon(
                            painterResource(CoreR.drawable.ic_x),
                            stringResource(CoreR.string.cancel_download),
                        )
                    }
                }
            }
        }
    }
}

private fun openNetworkSettings(context: Context) {
    try {
        context.startActivity(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY))
        return
    } catch (_: ActivityNotFoundException) {
        // The internet settings panel is optional on customized Android devices.
    } catch (_: SecurityException) {}
    Toast.makeText(context, CoreR.string.system_downloads_unavailable, Toast.LENGTH_LONG).show()
}

@Composable
@Preview
private fun DownloaderCardPendingPreview() {
    FindroidTheme {
        DownloaderCard(
            state = DownloaderState(status = DownloadManager.STATUS_PENDING),
            onCancelClick = {},
            onRetryClick = {},
        )
    }
}

@Composable
@Preview
private fun DownloaderCardDownloadingPreview() {
    FindroidTheme {
        DownloaderCard(
            state = DownloaderState(status = DownloadManager.STATUS_RUNNING, progress = 0.5f),
            onCancelClick = {},
            onRetryClick = {},
        )
    }
}

@Composable
@Preview
private fun DownloaderCardFailedPreview() {
    FindroidTheme {
        DownloaderCard(
            state =
                DownloaderState(
                    status = DownloadManager.STATUS_FAILED,
                    progress = 0.5f,
                    errorText = UiText.DynamicString("Not enough storage space"),
                ),
            onCancelClick = {},
            onRetryClick = {},
        )
    }
}
