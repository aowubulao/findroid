package dev.jdtech.jellyfin.utils

import dev.jdtech.jellyfin.core.presentation.downloader.DownloaderState
import dev.jdtech.jellyfin.models.FindroidItem
import dev.jdtech.jellyfin.models.FindroidSource
import dev.jdtech.jellyfin.models.UiText
import dev.jdtech.jellyfin.repository.DownloadReconciler

interface Downloader : DownloadReconciler {
    suspend fun downloadItem(
        item: FindroidItem,
        sourceId: String,
        storageIndex: Int = 0,
        retryDownloadId: Long? = null,
    ): Pair<Long, UiText?>

    suspend fun cancelDownload(item: FindroidItem, sourceId: String, downloadId: Long?)

    suspend fun deleteItem(item: FindroidItem, source: FindroidSource)

    suspend fun getProgress(downloadId: Long): DownloaderState
}
