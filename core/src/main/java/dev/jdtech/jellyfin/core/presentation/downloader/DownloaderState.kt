package dev.jdtech.jellyfin.core.presentation.downloader

import android.app.DownloadManager
import dev.jdtech.jellyfin.models.UiText

data class DownloaderState(
    val status: Int = 0,
    val progress: Float? = null,
    val reason: Int? = null,
    val errorText: UiText? = null,
    val preparing: Boolean = false,
) {
    val isActive: Boolean
        get() =
            status == DownloadManager.STATUS_PENDING ||
                status == DownloadManager.STATUS_RUNNING ||
                status == DownloadManager.STATUS_PAUSED

    val showCard: Boolean
        get() = preparing || isActive || status == DownloadManager.STATUS_FAILED
}
