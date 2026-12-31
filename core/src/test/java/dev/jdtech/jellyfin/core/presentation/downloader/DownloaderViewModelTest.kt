package dev.jdtech.jellyfin.core.presentation.downloader

import android.app.DownloadManager
import android.os.Looper
import dev.jdtech.jellyfin.core.presentation.dummy.dummyMovie
import dev.jdtech.jellyfin.models.FindroidItem
import dev.jdtech.jellyfin.models.FindroidSource
import dev.jdtech.jellyfin.models.FindroidSourceDto
import dev.jdtech.jellyfin.models.FindroidSourceType
import dev.jdtech.jellyfin.models.UiText
import dev.jdtech.jellyfin.utils.Downloader
import java.time.Duration
import java.util.UUID
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DownloaderViewModelTest {
    private val service = RecordingDownloader()
    private val model = DownloaderViewModel(service)
    private val looper = shadowOf(Looper.getMainLooper())
    private val remote = dummyMovie.sources.first()
    private val local =
        remote.copy(type = FindroidSourceType.LOCAL, path = "video.download", downloadId = 42L)
    private val movie = dummyMovie.copy(sources = listOf(remote, local))

    @Test
    fun reopenedScreenFollowsPausedTaskUntilItCompletes() {
        service.current = DownloaderState(DownloadManager.STATUS_RUNNING, 0.4f)
        model.update(movie)
        looper.idle()
        for (reason in
            listOf(
                DownloadManager.PAUSED_WAITING_FOR_NETWORK,
                DownloadManager.PAUSED_QUEUED_FOR_WIFI,
                DownloadManager.PAUSED_WAITING_TO_RETRY,
            )) {
            service.current =
                DownloaderState(status = DownloadManager.STATUS_PAUSED, reason = reason)
            looper.idleFor(Duration.ofSeconds(1))
            assertEquals(reason, model.state.value.reason)
            assertEquals(0.4f, model.state.value.progress)
            assertTrue(model.state.value.showCard)
            model.onAction(DownloaderAction.Download(movie))
        }
        assertEquals(0, service.starts)
        assertEquals(0, service.cancels)
        service.current = DownloaderState(DownloadManager.STATUS_RUNNING, 0.75f)
        looper.idleFor(Duration.ofSeconds(1))
        assertEquals(0.75f, model.state.value.progress)
        service.current = DownloaderState(DownloadManager.STATUS_SUCCESSFUL, 1f)
        looper.idleFor(Duration.ofSeconds(1))
        assertEquals(DownloaderEvent.Successful, runBlocking { model.events.first() })
        val queries = service.queries.size
        looper.idleFor(Duration.ofSeconds(5))
        assertEquals(queries, service.queries.size)
        assertTrue(service.queries.all { it == 42L })
    }

    @Test
    fun terminalFailureRemainsVisibleWithoutPollingAndCanBeCancelled() {
        service.current = DownloaderState(DownloadManager.STATUS_FAILED)
        model.update(movie)
        looper.idleFor(Duration.ofSeconds(5))
        assertEquals(listOf(42L), service.queries)
        assertTrue(model.state.value.showCard)
        model.onAction(DownloaderAction.CancelDownload(movie))
        looper.idle()
        assertEquals(1, service.cancels)
        assertFalse(model.state.value.showCard)
    }

    @Test
    fun slowPreparationCanBeCancelledBeforeAnySystemIdExists() {
        service.waitForServer = true
        model.onAction(DownloaderAction.Download(dummyMovie))
        looper.idle()
        assertTrue(model.state.value.preparing)
        model.onAction(DownloaderAction.CancelDownload(dummyMovie))
        looper.idle()
        assertEquals(1, service.cancels)
        assertFalse(model.state.value.showCard)
    }

    @Test
    fun cancellationCanBeRetriedWhenTheSystemServiceWasUnavailable() {
        service.current = DownloaderState(status = DownloadManager.STATUS_PAUSED)
        model.update(movie)
        looper.idle()
        service.removeUnavailable = true
        model.onAction(DownloaderAction.CancelDownload(movie))
        looper.idle()
        assertTrue(model.state.value.showCard)
        assertNotNull(model.state.value.errorText)
        service.removeUnavailable = false
        model.onAction(DownloaderAction.CancelDownload(movie))
        looper.idle()
        assertFalse(model.state.value.showCard)
    }

    private class RecordingDownloader : Downloader {
        var current = DownloaderState()
        val queries = mutableListOf<Long>()
        var starts = 0
        var cancels = 0
        var waitForServer = false
        var removeUnavailable = false

        override suspend fun reconcileDownloads(itemId: UUID?): List<FindroidSourceDto> =
            emptyList()

        override suspend fun getProgress(downloadId: Long): DownloaderState {
            queries.add(downloadId)
            return current
        }

        override suspend fun downloadItem(
            item: FindroidItem,
            sourceId: String,
            storageIndex: Int,
            retryDownloadId: Long?,
        ): Pair<Long, UiText?> {
            starts++
            if (waitForServer) awaitCancellation()
            return 77L to null
        }

        override suspend fun cancelDownload(
            item: FindroidItem,
            sourceId: String,
            downloadId: Long?,
        ) {
            if (removeUnavailable) throw SecurityException("provider unavailable")
            if (!waitForServer) assertEquals(42L, downloadId)
            cancels++
        }

        override suspend fun deleteItem(item: FindroidItem, source: FindroidSource) =
            error("Unexpected delete")
    }
}
