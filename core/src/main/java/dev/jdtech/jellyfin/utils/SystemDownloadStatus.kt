package dev.jdtech.jellyfin.utils

import android.app.DownloadManager
import android.net.Uri
import dev.jdtech.jellyfin.core.R
import dev.jdtech.jellyfin.core.presentation.downloader.DownloaderState
import dev.jdtech.jellyfin.models.DOWNLOAD_SUFFIX
import dev.jdtech.jellyfin.models.UiText
import java.io.File
import timber.log.Timber

private const val REQUEST_MARKER = "findroid-download-"

// A pending row may not expose its local URI yet. The HTTP fragment identifies this attempt
// in DownloadManager's history and is not transmitted to the server.
internal fun downloadUri(url: String, file: File): Uri =
    Uri.parse(url).buildUpon().fragment(REQUEST_MARKER + file.name).build()

internal fun DownloadManager.findUnlinkedRequests(paths: List<String>): Map<String, Long> {
    if (paths.isEmpty()) return emptyMap()
    val byName = paths.associateBy { File(it).name }
    val matches = mutableMapOf<String, Long>()
    checkNotNull(query(DownloadManager.Query())).use { cursor ->
        val id = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)
        val local = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI)
        val remote = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_URI)
        while (cursor.moveToNext()) {
            val path = cursor.getString(local)?.let { Uri.parse(it).path }
            val marker = cursor.getString(remote)?.let { Uri.parse(it).fragment }
            val match =
                path?.takeIf { byName[File(it).name] == it }
                    ?: marker
                        ?.takeIf { it.startsWith(REQUEST_MARKER) }
                        ?.let { byName[it.removePrefix(REQUEST_MARKER)] }
            if (match != null) matches[match] = cursor.getLong(id)
        }
    }
    return matches
}

internal fun DownloadManager.readStatus(id: Long): DownloaderState {
    try {
        query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
            if (!cursor.moveToFirst()) return failedDownload(R.string.download_task_missing)
            val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
            val total =
                cursor.getLong(
                    cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                )
            val bytes =
                cursor.getLong(
                    cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                )
            val progress =
                when {
                    status == DownloadManager.STATUS_SUCCESSFUL -> 1f
                    total > 0 && bytes >= 0 -> (bytes.toDouble() / total).toFloat().coerceIn(0f, 1f)
                    else -> null
                }
            return DownloaderState(
                status,
                progress,
                reason,
                errorText =
                    if (status == DownloadManager.STATUS_FAILED) failureReason(reason) else null,
            )
        }
    } catch (e: RuntimeException) {
        Timber.w(e, "Could not query download %d", id)
    }
    // A temporarily unavailable provider must not make a second request eligible for enqueue.
    return unavailableDownloadStatus()
}

internal fun unavailableDownloadStatus() =
    DownloaderState(
        status = DownloadManager.STATUS_PAUSED,
        errorText = UiText.StringResource(R.string.download_status_unavailable),
    )

internal fun failedDownload(message: Int) =
    DownloaderState(
        status = DownloadManager.STATUS_FAILED,
        errorText = UiText.StringResource(message),
    )

private fun failureReason(reason: Int): UiText =
    when (reason) {
        DownloadManager.ERROR_INSUFFICIENT_SPACE ->
            UiText.StringResource(R.string.download_insufficient_space)
        DownloadManager.ERROR_DEVICE_NOT_FOUND ->
            UiText.StringResource(R.string.storage_unavailable)
        DownloadManager.ERROR_CANNOT_RESUME ->
            UiText.StringResource(R.string.download_cannot_resume)
        DownloadManager.ERROR_HTTP_DATA_ERROR ->
            UiText.StringResource(R.string.download_transfer_error)
        in 400..599 -> UiText.StringResource(R.string.download_http_error, reason)
        else -> UiText.StringResource(R.string.download_system_error, reason)
    }

/** Called only for a successful system request, with the downloader's mutation lock held. */
internal fun completedDownloadPath(path: String): String? {
    val file = File(path)
    if (!path.endsWith(DOWNLOAD_SUFFIX)) return path.takeIf { file.isFile }
    val destination = File(path.removeSuffix(DOWNLOAD_SUFFIX))
    // The process may have stopped after the rename but before the Room transaction committed.
    if (!file.exists() && destination.isFile) return destination.path
    return destination.path.takeIf { file.isFile && file.renameTo(destination) }
}
