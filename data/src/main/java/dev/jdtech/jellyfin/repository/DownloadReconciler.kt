package dev.jdtech.jellyfin.repository

import dev.jdtech.jellyfin.models.FindroidSourceDto
import java.util.UUID

fun interface DownloadReconciler {
    /** Finish any completed system transfers before reading offline sources for this item. */
    suspend fun reconcileDownloads(itemId: UUID?): List<FindroidSourceDto>

    suspend fun reconcilePendingDownloads() {
        reconcileDownloads(null)
    }
}
