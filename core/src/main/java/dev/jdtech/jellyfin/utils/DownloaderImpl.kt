package dev.jdtech.jellyfin.utils

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.text.format.Formatter
import androidx.room3.withWriteTransaction
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.core.presentation.downloader.DownloaderState
import dev.jdtech.jellyfin.database.ServerDatabase
import dev.jdtech.jellyfin.models.DOWNLOAD_SUFFIX
import dev.jdtech.jellyfin.models.FindroidEpisode
import dev.jdtech.jellyfin.models.FindroidItem
import dev.jdtech.jellyfin.models.FindroidMediaStreamDto
import dev.jdtech.jellyfin.models.FindroidMovie
import dev.jdtech.jellyfin.models.FindroidSource
import dev.jdtech.jellyfin.models.FindroidSourceDto
import dev.jdtech.jellyfin.models.FindroidSourceType
import dev.jdtech.jellyfin.models.FindroidSources
import dev.jdtech.jellyfin.models.UiText
import dev.jdtech.jellyfin.models.toFindroidEpisodeDto
import dev.jdtech.jellyfin.models.toFindroidMediaStreamDto
import dev.jdtech.jellyfin.models.toFindroidMovieDto
import dev.jdtech.jellyfin.models.toFindroidSeasonDto
import dev.jdtech.jellyfin.models.toFindroidSegmentsDto
import dev.jdtech.jellyfin.models.toFindroidShowDto
import dev.jdtech.jellyfin.models.toFindroidSourceDto
import dev.jdtech.jellyfin.models.toFindroidTrickplayInfoDto
import dev.jdtech.jellyfin.models.toFindroidUserDataDto
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.work.ImagesDownloaderWorker
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

class DownloaderImpl(
    private val context: Context,
    private val room: ServerDatabase,
    private val jellyfinRepository: JellyfinRepository,
    private val appPreferences: AppPreferences,
    private val workManager: WorkManager,
) : Downloader {
    private val database = room.getServerDatabaseDao()
    private val downloadManager = context.getSystemService(DownloadManager::class.java)
    // A receiver, an open detail screen and a retry may all act on the same system request.
    private val mutations = Mutex()

    override suspend fun downloadItem(
        item: FindroidItem,
        sourceId: String,
        storageIndex: Int,
        retryDownloadId: Long?,
    ): Pair<Long, UiText?> =
        withContext(Dispatchers.IO) {
            try {
                val previous = mutations.withLock {
                    recoverUnlinkedRequests()
                    val saved = database.getSources(item.id).firstOrNull { it.id == sourceId }
                    reusableDownload(saved, retryDownloadId)?.let {
                        return@withContext it to null
                    }
                    saved
                }
                val source =
                    jellyfinRepository.getMediaSources(item.id, true).firstOrNull {
                        it.id == sourceId && it.type == FindroidSourceType.REMOTE
                    }
                        ?: return@withContext -1L to
                            UiText.StringResource(CoreR.string.download_source_unavailable)

                val locations = context.getExternalFilesDirs(null)
                val storage =
                    if (previous == null) locations.getOrNull(storageIndex)
                    else
                        locations.filterNotNull().firstOrNull {
                            File(it, "downloads") == File(previous.path).parentFile
                        }
                if (
                    storage == null ||
                        Environment.getExternalStorageState(storage) != Environment.MEDIA_MOUNTED
                ) {
                    return@withContext -1L to
                        UiText.StringResource(CoreR.string.storage_unavailable)
                }
                val available = StatFs(storage.path).availableBytes
                if (available < source.size) {
                    return@withContext -1L to
                        UiText.StringResource(
                            CoreR.string.not_enough_storage,
                            Formatter.formatFileSize(context, source.size),
                            Formatter.formatFileSize(context, available),
                        )
                }
                val dir = File(storage, "downloads")
                if (!dir.isDirectory && !dir.mkdirs())
                    return@withContext -1L to
                        UiText.StringResource(CoreR.string.storage_unavailable)

                // Finish network lookups before handing any transfers to Android.
                val episode = item as? FindroidEpisode
                val show =
                    if (previous == null && episode != null)
                        jellyfinRepository.getShow(episode.seriesId)
                    else null
                val season =
                    if (previous == null && episode != null)
                        jellyfinRepository.getSeason(episode.seasonId)
                    else null
                val segments =
                    if (previous == null) jellyfinRepository.getSegments(item.id) else emptyList()
                val userId = jellyfinRepository.getUserId()
                val serverId = appPreferences.getValue(appPreferences.currentServer)

                mutations.withLock {
                    val current = database.getSources(item.id).firstOrNull { it.id == sourceId }
                    reusableDownload(current, retryDownloadId)?.let {
                        return@withContext it to null
                    }
                    if (current != previous)
                        return@withContext -1L to
                            UiText.StringResource(CoreR.string.download_task_missing)

                    withContext(NonCancellable) {
                        val id =
                            enqueueDownloads(item, source, dir, current) {
                                if (current == null) {
                                    if (item is FindroidMovie)
                                        database.insertMovie(item.toFindroidMovieDto(serverId))
                                    if (show != null && season != null && episode != null) {
                                        database.insertShow(show.toFindroidShowDto(serverId))
                                        database.insertSeason(season.toFindroidSeasonDto())
                                        database.insertEpisode(
                                            episode.toFindroidEpisodeDto(serverId)
                                        )
                                    }
                                    database.insertUserData(item.toFindroidUserDataDto(userId))
                                    for (segment in segments) database.insertSegment(
                                        segment.toFindroidSegmentsDto(item.id)
                                    )
                                }
                            }
                        show?.let { startImagesDownloader(it) }
                        season?.let { startImagesDownloader(it) }
                        startImagesDownloader(item, id)
                        id to null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e)
                -1L to
                    (e.localizedMessage?.let { UiText.DynamicString(it) }
                        ?: UiText.StringResource(CoreR.string.unknown_error))
            }
        }

    private suspend fun enqueueDownloads(
        item: FindroidItem,
        source: FindroidSource,
        directory: File,
        previous: FindroidSourceDto?,
        saveMetadata: suspend () -> Unit,
    ): Long {
        // Android may still own the old path while a retry begins.
        val file = File(directory, "${item.id}.${source.id}.${UUID.randomUUID()}$DOWNLOAD_SUFFIX")
        if (previous != null) {
            val retries = planStreamRetries(item, source, directory)
            room.withWriteTransaction<Unit> {
                database.setRetryPath(previous.id, file.path)
                for (retry in retries) database.insertMediaStream(retry)
            }
            val id =
                try {
                    enqueue(
                        source.path,
                        item.name,
                        file,
                        DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED,
                    )
                } catch (e: RuntimeException) {
                    // Also covers providers that accepted a request before reporting an error.
                    val accepted =
                        downloadManager.findUnlinkedRequests(listOf(file.path))[file.path]
                    if (accepted == null) {
                        discardReplacement(previous.id)
                        throw e
                    }
                    accepted
                }
            finishReplacement(previous, file.path, id)
            resumeStreamRetries()
            return id
        }
        val trickplay =
            (item as? FindroidSources)
                ?.trickplayInfo
                ?.get(source.id)
                ?.toFindroidTrickplayInfoDto(source.id)

        val streams =
            source.mediaStreams
                .filter { it.isExternal && !it.path.isNullOrBlank() }
                .map { stream ->
                    val streamId = UUID.randomUUID()
                    val path =
                        File(directory, "${item.id}.${source.id}.$streamId$DOWNLOAD_SUFFIX").path
                    stream to stream.toFindroidMediaStreamDto(streamId, source.id, path)
                }

        // Commit the destinations before enqueue. If the process dies at either side of the
        // provider call, the next reader can match the existing request to its original row.
        room.withWriteTransaction<Unit> {
            saveMetadata()
            database.insertSource(source.toFindroidSourceDto(item.id, file.path))
            database.deleteMediaStreamsBySourceId(source.id)
            for ((_, saved) in streams) database.insertMediaStream(saved)
            if (trickplay != null) database.insertTrickplayInfo(trickplay)
        }
        // Once the main request exists, all of its external streams have also been considered.
        for ((stream, saved) in streams) {
            val streamDownloadId =
                try {
                    enqueue(
                        requireNotNull(stream.path),
                        stream.title,
                        File(saved.path),
                        DownloadManager.Request.VISIBILITY_HIDDEN,
                    )
                } catch (e: RuntimeException) {
                    Timber.w(e, "Could not enqueue external stream")
                    continue
                }
            database.setMediaStreamDownloadId(saved.id, streamDownloadId)
        }
        val id =
            try {
                enqueue(
                    source.path,
                    item.name,
                    file,
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED,
                )
            } catch (e: RuntimeException) {
                val accepted = downloadManager.findUnlinkedRequests(listOf(file.path))[file.path]
                if (accepted == null) {
                    removeFiles(
                        database.getMediaStreamsBySourceId(source.id).map {
                            it.downloadId to it.path
                        }
                    )
                    throw e
                }
                accepted
            }
        database.setSourceDownloadId(source.id, id)
        return id
    }

    private suspend fun finishReplacement(previous: FindroidSourceDto, path: String, id: Long) {
        // Keep the old request and its failure available until Android has accepted the new one.
        // retryPath stays durable through cleanup so a process restart can finish the handover.
        removeFiles(listOf(previous.downloadId to previous.path))
        database.replaceSourceDownload(previous.id, path, id)
    }

    private suspend fun planStreamRetries(
        item: FindroidItem,
        source: FindroidSource,
        directory: File,
    ): List<FindroidMediaStreamDto> {
        val previous = database.getMediaStreamsBySourceId(source.id).toMutableList()
        val retries = mutableListOf<FindroidMediaStreamDto>()
        for (stream in source.mediaStreams.filter { it.isExternal && !it.path.isNullOrBlank() }) {
            val old = previous.firstOrNull {
                it.type == stream.type &&
                    it.title == stream.title &&
                    it.language == stream.language &&
                    it.codec == stream.codec
            }
            if (old != null) {
                previous.remove(old)
                if (!old.path.endsWith(DOWNLOAD_SUFFIX) && File(old.path).isFile) continue
                if (
                    old.downloadId?.let {
                        progressLocked(it).status != DownloadManager.STATUS_FAILED
                    } == true
                )
                    continue
            }
            val streamId = UUID.randomUUID()
            val path = File(directory, "${item.id}.${source.id}.$streamId$DOWNLOAD_SUFFIX").path
            val saved = old ?: stream.toFindroidMediaStreamDto(streamId, source.id, path)
            retries.add(saved.copy(retryPath = path, retryUrl = stream.path))
        }
        return retries
    }

    private suspend fun discardReplacement(sourceId: String) {
        room.withWriteTransaction<Unit> {
            database.deleteUnstartedRetryStreams(sourceId)
            database.clearStreamRetries(sourceId)
            database.setRetryPath(sourceId, null)
        }
    }

    // Only subtitle retries whose replacement video has been accepted are eligible here.
    // The staged URL also lets a restarted process hand them to Android while offline.
    private suspend fun resumeStreamRetries() {
        val retries = database.getPendingStreamRetries()
        if (retries.isEmpty()) return
        val matches =
            try {
                downloadManager.findUnlinkedRequests(retries.mapNotNull { it.retryPath })
            } catch (e: RuntimeException) {
                Timber.w(e, "Could not query subtitle downloads")
                return
            }
        for (stream in retries) {
            val path = requireNotNull(stream.retryPath)
            try {
                val id =
                    matches[path]
                        ?: enqueue(
                            requireNotNull(stream.retryUrl),
                            stream.title,
                            File(path),
                            DownloadManager.Request.VISIBILITY_HIDDEN,
                        )
                if (path != stream.path) removeFiles(listOf(stream.downloadId to stream.path))
                database.insertMediaStream(
                    stream.copy(path = path, downloadId = id, retryPath = null, retryUrl = null)
                )
            } catch (e: RuntimeException) {
                Timber.w(e, "Could not resume the subtitle request")
            }
        }
    }

    private suspend fun recoverUnlinkedRequests() {
        val sources = database.getUnlinkedSources()
        val streams = database.getUnlinkedMediaStreams()
        val replacements = database.getPendingReplacements()
        val matches =
            downloadManager.findUnlinkedRequests(
                sources.map { it.path } +
                    streams.map { it.path } +
                    replacements.mapNotNull { it.retryPath }
            )
        for (source in sources) matches[source.path]?.let {
            database.setSourceDownloadId(source.id, it)
        }
        for (stream in streams) matches[stream.path]?.let {
            database.setMediaStreamDownloadId(stream.id, it)
        }
        for (source in replacements) {
            val path = requireNotNull(source.retryPath)
            val id = matches[path]
            if (id == null) discardReplacement(source.id) else finishReplacement(source, path, id)
        }
        resumeStreamRetries()
    }

    override suspend fun reconcileDownloads(itemId: UUID?): List<FindroidSourceDto> =
        withContext(Dispatchers.IO) {
            mutations.withLock {
                val saved =
                    if (itemId == null) database.getSourcesWithPendingFiles()
                    else database.getSources(itemId)
                if (saved.isEmpty()) return@withLock emptyList()
                try {
                    recoverUnlinkedRequests()
                } catch (e: RuntimeException) {
                    Timber.w(e, "System downloads unavailable during recovery")
                    return@withLock saved
                }
                val sources =
                    if (itemId == null) database.getSourcesWithPendingFiles()
                    else database.getSources(itemId)
                for (source in sources) {
                    if (source.path.endsWith(DOWNLOAD_SUFFIX))
                        source.downloadId?.let { progressLocked(it) }
                    for (stream in database.getMediaStreamsBySourceId(source.id)) {
                        if (stream.path.endsWith(DOWNLOAD_SUFFIX))
                            stream.downloadId?.let { progressLocked(it) }
                    }
                }
                if (itemId == null) emptyList() else database.getSources(itemId)
            }
        }

    private suspend fun reusableDownload(source: FindroidSourceDto?, retryId: Long?): Long? {
        val id = source?.downloadId ?: return null
        if (id != retryId || !source.path.endsWith(DOWNLOAD_SUFFIX)) return id
        return id.takeUnless { progressLocked(id).status == DownloadManager.STATUS_FAILED }
    }

    private fun enqueue(url: String, title: String, file: File, visibility: Int): Long {
        val request =
            DownloadManager.Request(downloadUri(url, file))
                .setTitle(title)
                .setAllowedOverMetered(
                    appPreferences.getValue(appPreferences.downloadOverMobileData)
                )
                .setAllowedOverRoaming(appPreferences.getValue(appPreferences.downloadWhenRoaming))
                .setNotificationVisibility(visibility)
                .setDestinationUri(Uri.fromFile(file))
        return downloadManager.enqueue(request).also {
            check(it >= 0) { context.getString(CoreR.string.download_failed) }
        }
    }

    override suspend fun getProgress(downloadId: Long): DownloaderState =
        withContext(Dispatchers.IO) {
            try {
                mutations.withLock { progressLocked(downloadId) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                Timber.w(e, "Could not reconcile system download %d", downloadId)
                unavailableDownloadStatus()
            }
        }

    private suspend fun progressLocked(id: Long): DownloaderState {
        val state = downloadManager.readStatus(id)
        if (state.isActive) return state
        var source = database.getSourceByDownloadId(id)
        var stream = if (source == null) database.getMediaStreamByDownloadId(id) else null
        if (source == null && stream == null) {
            recoverUnlinkedRequests()
            source = database.getSourceByDownloadId(id)
            stream = if (source == null) database.getMediaStreamByDownloadId(id) else null
        }
        val path =
            source?.path
                ?: stream?.path
                ?: return failedDownload(CoreR.string.download_task_missing)
        // Android may have pruned its entry after a successful rename, even before Room
        // committed the new path. Only this app creates the final file for this attempt.
        val file = File(path)
        val finalFile = File(path.removeSuffix(DOWNLOAD_SUFFIX))
        val alreadyMoved = finalFile.isFile && (file == finalFile || !file.exists())
        if (!alreadyMoved && state.status != DownloadManager.STATUS_SUCCESSFUL) return state
        val completed =
            if (alreadyMoved) finalFile.path
            else
                completedDownloadPath(path)
                    ?: return failedDownload(CoreR.string.download_file_unavailable)
        if (path != completed) {
            if (source != null) database.setSourcePath(source.id, completed)
            else if (stream != null) database.setMediaStreamPath(stream.id, completed)
        }
        return DownloaderState(status = DownloadManager.STATUS_SUCCESSFUL, progress = 1f)
    }

    override suspend fun cancelDownload(item: FindroidItem, sourceId: String, downloadId: Long?) =
        withContext(Dispatchers.IO) {
            mutations.withLock {
                val saved =
                    database.getSources(item.id).firstOrNull { it.id == sourceId }
                        ?: return@withLock
                if (saved.downloadId != downloadId) return@withLock
                recoverUnlinkedRequests()
                database
                    .getSources(item.id)
                    .firstOrNull { it.id == sourceId }
                    ?.let { removeSource(item, it) }
                Unit
            }
        }

    override suspend fun deleteItem(item: FindroidItem, source: FindroidSource) =
        cancelDownload(item, source.id, source.downloadId)

    private suspend fun downloadFiles(source: FindroidSourceDto): List<Pair<Long?, String>> =
        listOf(source.downloadId to source.path) +
            database.getMediaStreamsBySourceId(source.id).map { it.downloadId to it.path }

    private fun removeFiles(files: List<Pair<Long?, String>>) {
        val ids = files.mapNotNull { it.first }
        if (ids.isNotEmpty()) downloadManager.remove(*ids.toLongArray())
        for ((_, path) in files) File(path).delete()
    }

    private suspend fun removeSource(item: FindroidItem, source: FindroidSourceDto) =
        withContext(NonCancellable) {
            val files = downloadFiles(source)
            removeFiles(files)
            val removedItems = mutableListOf<UUID>()
            room.withWriteTransaction {
                database.deleteMediaStreamsBySourceId(source.id)
                database.deleteSource(source.id)
                if (database.getSources(item.id).isEmpty()) {
                    removedItems.add(item.id)
                    when (item) {
                        is FindroidMovie -> database.deleteMovie(item.id)
                        is FindroidEpisode -> {
                            database.deleteEpisode(item.id)
                            if (database.getEpisodesBySeasonId(item.seasonId).isEmpty()) {
                                database.deleteSeason(item.seasonId)
                                removedItems.add(item.seasonId)
                                if (database.getSeasonsByShowId(item.seriesId).isEmpty()) {
                                    database.deleteShow(item.seriesId)
                                    removedItems.add(item.seriesId)
                                }
                            }
                        }
                    }
                    for (id in removedItems) database.deleteUserData(id)
                }
            }
            File(context.filesDir, "trickplay/${item.id}/${source.id}").deleteRecursively()
            for (id in removedItems) {
                File(context.filesDir, "trickplay/$id").deleteRecursively()
                File(context.filesDir, "images/$id").deleteRecursively()
            }
        }

    private fun startImagesDownloader(item: FindroidItem, downloadId: Long = -1L) {
        val request =
            OneTimeWorkRequestBuilder<ImagesDownloaderWorker>()
                .setInputData(
                    workDataOf(
                        ImagesDownloaderWorker.KEY_ITEM_ID to item.id.toString(),
                        ImagesDownloaderWorker.KEY_DOWNLOAD_ID to downloadId,
                    )
                )
                .build()
        try {
            workManager.enqueue(request)
        } catch (e: RuntimeException) {
            Timber.w(e, "Could not schedule offline artwork")
        }
    }
}
