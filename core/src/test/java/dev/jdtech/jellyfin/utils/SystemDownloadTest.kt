package dev.jdtech.jellyfin.utils

import android.app.DownloadManager
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.Environment
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.work.Configuration
import androidx.work.WorkManager
import dev.jdtech.jellyfin.core.R
import dev.jdtech.jellyfin.core.presentation.dummy.dummyMovie
import dev.jdtech.jellyfin.database.ServerDatabase
import dev.jdtech.jellyfin.models.DOWNLOAD_SUFFIX
import dev.jdtech.jellyfin.models.UiText
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import java.io.File
import java.lang.reflect.Proxy
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDownloadManager
import org.robolectric.shadows.ShadowEnvironment

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], shadows = [DownloadManagerWithReasons::class])
class SystemDownloadTest {
    private lateinit var room: ServerDatabase
    private lateinit var downloader: DownloaderImpl
    private lateinit var system: DownloadManagerWithReasons
    private val remote =
        dummyMovie.sources.first().let {
            it.copy(
                id = "source",
                path = "https://example.org/video",
                mediaStreams =
                    listOf(
                        it.mediaStreams
                            .first()
                            .copy(isExternal = true, path = "https://example.org/subtitle")
                    ),
            )
        }
    private val movie = dummyMovie.copy(sources = listOf(remote))
    private var online = true

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        ShadowEnvironment.setExternalStorageState(
            app.getExternalFilesDir(null)!!,
            Environment.MEDIA_MOUNTED,
        )
        if (!WorkManager.isInitialized())
            WorkManager.initialize(app, Configuration.Builder().build())
        room =
            Room.inMemoryDatabaseBuilder(app, ServerDatabase::class.java)
                .setDriver(AndroidSQLiteDriver())
                .build()
        system = Shadow.extract(app.getSystemService(DownloadManager::class.java))
        val userId = UUID.randomUUID()
        val repository =
            Proxy.newProxyInstance(
                JellyfinRepository::class.java.classLoader,
                arrayOf(JellyfinRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getMediaSources" -> {
                        check(online)
                        listOf(remote)
                    }
                    "getSegments" -> emptyList<Any>()
                    "getUserId" -> userId
                    else -> error("Unexpected call to ${method.name}")
                }
            } as JellyfinRepository
        val prefs = app.getSharedPreferences("downloads", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("pref_downloads_mobile_data", true).apply()
        downloader =
            DownloaderImpl(
                app,
                room,
                repository,
                AppPreferences(prefs),
                WorkManager.getInstance(app),
            )
    }

    @After fun close() = room.close()

    @Test
    fun waitingForWifiRetainsProgressAndReusesTheSystemRequestEvenWithoutTheServer() = runBlocking {
        val (id, error) = downloader.downloadItem(movie, remote.id)
        assertNull(error)
        val dao = room.getServerDatabaseDao()
        val source = requireNotNull(dao.getSourceByDownloadId(id))
        val path = File(source.path)
        path.writeText("partial")
        assertTrue(shadowOf(system.getRequest(id)).allowedOverMetered)
        assertFalse(shadowOf(system.getRequest(id)).allowedOverRoaming)
        system.set(
            id,
            DownloadManager.STATUS_PAUSED,
            DownloadManager.PAUSED_QUEUED_FOR_WIFI,
            45,
            100,
        )
        val paused = downloader.getProgress(id)
        assertTrue(paused.isActive && paused.showCard)
        assertEquals(DownloadManager.PAUSED_QUEUED_FOR_WIFI, paused.reason)
        assertEquals(0.45f, paused.progress)
        online = false
        assertEquals(id, downloader.downloadItem(movie, remote.id).first)
        assertEquals(id, downloader.downloadItem(movie, remote.id, retryDownloadId = id).first)
        assertEquals(2, system.requestCount)
        system.set(id, DownloadManager.STATUS_RUNNING, 0, 65, 100)
        assertEquals(0.65f, downloader.getProgress(id).progress)
        system.set(id, DownloadManager.STATUS_SUCCESSFUL)
        awaitAll(async { downloader.getProgress(id) }, async { downloader.getProgress(id) })
            .forEach { assertEquals(DownloadManager.STATUS_SUCCESSFUL, it.status) }
        assertFalse(path.exists())
        assertEquals("partial", File(requireNotNull(dao.getSourceByDownloadId(id)).path).readText())
    }

    @Test
    fun failedAttemptSurvivesOfflineRetryAndOnlyOneReplacementIsCreated() = runBlocking {
        val dao = room.getServerDatabaseDao()
        val (oldId, error) = downloader.downloadItem(movie, remote.id)
        assertNull(error)
        val oldSource = requireNotNull(dao.getSourceByDownloadId(oldId))
        val subtitleId =
            requireNotNull(dao.getMediaStreamsBySourceId(remote.id).single().downloadId)
        val temp = File(oldSource.path)
        temp.writeText("incomplete")
        system.set(oldId, DownloadManager.STATUS_FAILED, 503)
        val failed = downloader.getProgress(oldId)
        assertTrue(failed.showCard)
        assertFalse(failed.isActive)
        assertEquals(
            R.string.download_http_error,
            (failed.errorText as UiText.StringResource).resId,
        )
        assertEquals(oldSource, dao.getSourceByDownloadId(oldId))
        assertTrue(temp.isFile)
        online = false
        assertEquals(-1L, downloader.downloadItem(movie, remote.id, retryDownloadId = oldId).first)
        assertTrue(temp.isFile)
        online = true
        val attempts =
            List(2) {
                    async {
                        downloader.downloadItem(movie, remote.id, retryDownloadId = oldId).first
                    }
                }
                .awaitAll()
        assertEquals(attempts.first(), attempts.last())
        val newId = attempts.first()
        assertNotEquals(oldId, newId)
        assertNull(system.getRequest(oldId))
        assertNotNull(system.getRequest(subtitleId))
        assertFalse(temp.exists())
        val newSource = requireNotNull(dao.getSourceByDownloadId(newId))
        assertEquals(temp.parent, File(newSource.path).parent)
        assertNotEquals(oldSource.path, newSource.path)
        downloader.getProgress(oldId)
        assertEquals(newSource, dao.getSourceByDownloadId(newId))
        downloader.cancelDownload(movie, remote.id, newId)
        assertEquals(0, system.requestCount)
        assertTrue(dao.getSources(movie.id).isEmpty())
    }

    @Test
    fun failedRenameKeepsTheRecordAndAnInterruptedRenameCanBeReconciled() = runBlocking {
        val (id, error) = downloader.downloadItem(movie, remote.id)
        assertNull(error)
        val dao = room.getServerDatabaseDao()
        val path = requireNotNull(dao.getSourceByDownloadId(id)).path
        system.set(id, DownloadManager.STATUS_SUCCESSFUL)
        assertEquals(DownloadManager.STATUS_FAILED, downloader.getProgress(id).status)
        assertEquals(path, dao.getSourceByDownloadId(id)?.path)
        val finalPath = path.removeSuffix(DOWNLOAD_SUFFIX)
        File(finalPath).writeText("video")
        RuntimeEnvironment.getApplication().getSystemService(DownloadManager::class.java).remove(id)
        assertEquals(DownloadManager.STATUS_SUCCESSFUL, downloader.getProgress(id).status)
        assertEquals(finalPath, dao.getSourceByDownloadId(id)?.path)
    }

    @Test
    fun recoveryReattachesUnrecordedSystemIdsAndFinalizesAMissedSubtitleBroadcast() = runBlocking {
        val (id, error) = downloader.downloadItem(movie, remote.id)
        assertNull(error)
        val dao = room.getServerDatabaseDao()
        val source = requireNotNull(dao.getSourceByDownloadId(id))
        val stream = dao.getMediaStreamsBySourceId(source.id).single()
        val streamId = requireNotNull(stream.downloadId)
        // Recreate the durable state at process death between enqueue and saving its returned ID.
        dao.insertSource(source.copy(downloadId = null))
        dao.insertMediaStream(stream.copy(downloadId = null))
        system.hideLocalUris = true
        system.set(id, DownloadManager.STATUS_PAUSED, DownloadManager.PAUSED_QUEUED_FOR_WIFI)
        File(stream.path).writeText("subtitles")
        system.set(streamId, DownloadManager.STATUS_SUCCESSFUL)
        online = false
        assertEquals(id, downloader.downloadItem(movie, remote.id).first)
        downloader.reconcileDownloads(movie.id)
        assertEquals(id, dao.getSources(movie.id).single().downloadId)
        assertEquals(2, system.requestCount)
        val saved = requireNotNull(dao.getMediaStreamByDownloadId(streamId))
        assertEquals(stream.path.removeSuffix(DOWNLOAD_SUFFIX), saved.path)
        assertEquals("subtitles", File(saved.path).readText())
    }

    @Test
    fun rejectedReplacementKeepsTheOldFailurePartialFileAndSubtitles() = runBlocking {
        val (id, error) = downloader.downloadItem(movie, remote.id)
        assertNull(error)
        val dao = room.getServerDatabaseDao()
        val old = requireNotNull(dao.getSourceByDownloadId(id))
        val subtitle = dao.getMediaStreamsBySourceId(remote.id).single()
        File(old.path).writeText("partial video")
        system.set(id, DownloadManager.STATUS_FAILED, 503)
        system.set(requireNotNull(subtitle.downloadId), DownloadManager.STATUS_FAILED, 503)
        system.rejectMain = true
        assertEquals(-1L, downloader.downloadItem(movie, remote.id, retryDownloadId = id).first)
        assertEquals(old, dao.getSourceByDownloadId(id))
        assertEquals(subtitle, dao.getMediaStreamsBySourceId(remote.id).single())
        assertEquals(503, downloader.getProgress(id).reason)
        assertEquals("partial video", File(old.path).readText())
        assertEquals(2, system.requestCount)
    }

    @Test
    fun interruptedReplacementAdoptsTheAcceptedIdBeforeTheNextRetry() = runBlocking {
        val (oldId, error) = downloader.downloadItem(movie, remote.id)
        assertNull(error)
        val dao = room.getServerDatabaseDao()
        val old = requireNotNull(dao.getSourceByDownloadId(oldId))
        system.set(oldId, DownloadManager.STATUS_FAILED, 503)
        val newFile = File(File(old.path).parentFile, "replacement.download")
        dao.setRetryPath(old.id, newFile.path)
        val subtitle = dao.getMediaStreamsBySourceId(old.id).single()
        val oldSubtitleId = requireNotNull(subtitle.downloadId)
        system.set(oldSubtitleId, DownloadManager.STATUS_FAILED, 503)
        val subtitlePath = File(newFile.parentFile, "replacement-subtitle.download").path
        dao.insertMediaStream(
            subtitle.copy(retryPath = subtitlePath, retryUrl = remote.mediaStreams.single().path)
        )
        val manager =
            RuntimeEnvironment.getApplication().getSystemService(DownloadManager::class.java)
        val newId =
            manager.enqueue(
                DownloadManager.Request(downloadUri(remote.path, newFile))
                    .setDestinationUri(android.net.Uri.fromFile(newFile))
            )
        system.hideLocalUris = true
        online = false
        assertEquals(newId, downloader.reconcileDownloads(movie.id).single().downloadId)
        val recoveredSubtitle = dao.getMediaStreamsBySourceId(old.id).single()
        assertEquals(subtitlePath, recoveredSubtitle.path)
        assertNotNull(system.getRequest(requireNotNull(recoveredSubtitle.downloadId)))
        assertNull(system.getRequest(oldSubtitleId))
        assertNull(recoveredSubtitle.retryUrl)
        assertEquals(
            newId,
            downloader.downloadItem(movie, remote.id, retryDownloadId = oldId).first,
        )
        assertNull(system.getRequest(oldId))
        assertEquals(2, system.requestCount)
        assertNull(dao.getSourceByDownloadId(newId)?.retryPath)
    }
}

@Implements(DownloadManager::class)
class DownloadManagerWithReasons : ShadowDownloadManager() {
    private val rows = mutableMapOf<Long, Array<Any>>()

    fun set(id: Long, status: Int, reason: Int = 0, bytes: Long = 0, total: Long = -1) {
        rows[id] = arrayOf(status, reason, bytes, total)
    }

    private val enqueued = mutableListOf<Long>()
    var hideLocalUris = false
    var rejectMain = false

    @Implementation
    override fun enqueue(request: DownloadManager.Request): Long {
        if (
            rejectMain &&
                shadowOf(request).notificationVisibility ==
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
        ) {
            throw IllegalArgumentException("System rejected the main request")
        }
        return super.enqueue(request).also { enqueued.add(it) }
    }

    @Implementation
    override fun query(query: DownloadManager.Query): Cursor {
        val ids = shadowOf(query).ids?.toList() ?: enqueued
        return MatrixCursor(
                arrayOf(
                    DownloadManager.COLUMN_STATUS,
                    DownloadManager.COLUMN_REASON,
                    DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR,
                    DownloadManager.COLUMN_TOTAL_SIZE_BYTES,
                    DownloadManager.COLUMN_ID,
                    DownloadManager.COLUMN_LOCAL_URI,
                    DownloadManager.COLUMN_URI,
                )
            )
            .apply {
                for (id in ids) {
                    val request = getRequest(id) ?: continue
                    val saved = shadowOf(request)
                    val state = rows[id] ?: arrayOf<Any>(DownloadManager.STATUS_PENDING, 0, 0L, -1L)
                    addRow(
                        state.toList() +
                            listOf(
                                id,
                                if (hideLocalUris) null else saved.destination.toString(),
                                saved.uri.toString(),
                            )
                    )
                }
            }
    }
}
