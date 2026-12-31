package dev.jdtech.jellyfin.core.presentation.downloader

import android.app.DownloadManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.core.R
import dev.jdtech.jellyfin.models.FindroidItem
import dev.jdtech.jellyfin.models.FindroidSourceType
import dev.jdtech.jellyfin.models.UiText
import dev.jdtech.jellyfin.utils.Downloader
import dev.jdtech.jellyfin.utils.failedDownload
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

@HiltViewModel
class DownloaderViewModel @Inject constructor(private val downloader: Downloader) : ViewModel() {
    private val _state = MutableStateFlow(DownloaderState())
    val state = _state.asStateFlow()

    private val eventsChannel = Channel<DownloaderEvent>(Channel.BUFFERED)
    val events = eventsChannel.receiveAsFlow()

    private var sourceId: String? = null
    private var downloadId: Long? = null
    private var tracking: Job? = null
    private var removal: Job? = null

    fun update(item: FindroidItem) {
        if (_state.value.preparing || removal?.isActive == true) return
        val source = item.sources.firstOrNull { it.isDownloading }
        if (source == null) {
            if (item.sources.any { it.isDownloaded })
                viewModelScope.launch { downloader.reconcileDownloads(item.id) }
            return
        }
        if (source.id == sourceId && source.downloadId == downloadId) return
        tracking?.cancel()
        sourceId = source.id
        downloadId = source.downloadId
        _state.value = DownloaderState(status = DownloadManager.STATUS_PENDING)
        tracking = viewModelScope.launch {
            val restored = downloader.reconcileDownloads(item.id).firstOrNull { it.id == source.id }
            val id = restored?.downloadId ?: source.downloadId
            downloadId = id
            if (id == null) _state.value = failedDownload(R.string.download_task_missing)
            else pollDownloadProgress(id)
        }
    }

    private fun download(item: FindroidItem, storageIndex: Int) {
        if (_state.value.isActive || _state.value.preparing || removal?.isActive == true) return
        val selected =
            sourceId
                ?: item.sources.firstOrNull { it.isDownloading }?.id
                ?: item.sources.firstOrNull { it.type == FindroidSourceType.REMOTE }?.id
                ?: return
        val retryId = downloadId.takeIf { _state.value.status == DownloadManager.STATUS_FAILED }
        sourceId = selected
        tracking?.cancel()
        _state.value = DownloaderState(preparing = true)
        tracking = viewModelScope.launch {
            val (id, error) = downloader.downloadItem(item, selected, storageIndex, retryId)
            if (id < 0) {
                downloadId =
                    downloader
                        .reconcileDownloads(item.id)
                        .firstOrNull { it.id == selected }
                        ?.downloadId
                _state.value =
                    DownloaderState(status = DownloadManager.STATUS_FAILED, errorText = error)
            } else {
                downloadId = id
                pollDownloadProgress(id)
            }
        }
    }

    private suspend fun pollDownloadProgress(id: Long) {
        var lastProgress: Float? = null
        while (true) {
            val current = downloader.getProgress(id)
            val progress =
                current.progress
                    ?: lastProgress.takeIf { current.status == DownloadManager.STATUS_PAUSED }
            _state.value = current.copy(progress = progress)
            lastProgress = progress
            if (current.status == DownloadManager.STATUS_SUCCESSFUL)
                eventsChannel.send(DownloaderEvent.Successful)
            if (!current.isActive) return
            delay(1_000)
        }
    }

    private fun removeDownload(item: FindroidItem, completed: Boolean) {
        if (removal?.isActive == true) return
        val preparing = _state.value.preparing
        val previous = tracking
        previous?.cancel()
        removal = viewModelScope.launch {
            previous?.join()
            val local = item.sources.firstOrNull { it.isDownloaded }
            try {
                if (completed && local != null) {
                    sourceId = local.id
                    downloadId = local.downloadId
                    downloader.deleteItem(item, local)
                } else
                    sourceId?.let { selected ->
                        if (preparing || downloadId == null) {
                            downloadId =
                                downloader
                                    .reconcileDownloads(item.id)
                                    .firstOrNull { it.id == selected }
                                    ?.downloadId
                        }
                        downloader.cancelDownload(item, selected, downloadId)
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (_: RuntimeException) {
                _state.value =
                    DownloaderState(
                        status = DownloadManager.STATUS_FAILED,
                        errorText = UiText.StringResource(R.string.download_remove_failed),
                    )
                return@launch
            }
            val refresh = completed || downloadId != null || item.sources.any { it.isDownloading }
            sourceId = null
            downloadId = null
            _state.value = DownloaderState()
            if (refresh) eventsChannel.send(DownloaderEvent.Deleted)
        }
    }

    fun onAction(action: DownloaderAction) {
        when (action) {
            is DownloaderAction.Download -> download(action.item, action.storageIndex)
            is DownloaderAction.DeleteDownload -> removeDownload(action.item, completed = true)
            is DownloaderAction.CancelDownload -> removeDownload(action.item, completed = false)
        }
    }
}
