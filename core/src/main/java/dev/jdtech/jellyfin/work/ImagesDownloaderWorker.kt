package dev.jdtech.jellyfin.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.repository.JellyfinRepository
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber

@HiltWorker
class ImagesDownloaderWorker
@AssistedInject
constructor(
    @Assisted private val appContext: Context,
    @Assisted private val params: WorkerParameters,
    private val repository: JellyfinRepository,
    private val database: ServerDatabaseDao,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val itemId = UUID.fromString(params.inputData.getString(KEY_ITEM_ID))
        val downloadId = params.inputData.getLong(KEY_DOWNLOAD_ID, -1L)
        if (downloadId != -1L) downloadTrickplay(downloadId)
        downloadImages(itemId = itemId)
        return Result.success()
    }

    private suspend fun downloadTrickplay(downloadId: Long) =
        withContext(Dispatchers.IO) {
            val source = database.getSourceByDownloadId(downloadId) ?: return@withContext
            val info = database.getTrickplayInfo(source.id) ?: return@withContext
            val tilesPerImage = info.tileWidth.toLong() * info.tileHeight
            if (tilesPerImage <= 0) return@withContext
            val count = ((info.thumbnailCount + tilesPerImage - 1) / tilesPerImage).toInt()
            val dir = File(appContext.filesDir, "trickplay/${source.itemId}/${source.id}")
            dir.mkdirs()
            for (index in 0 until count) {
                val file = File(dir, index.toString())
                if (file.isFile) continue
                val bytes =
                    repository.getTrickplayData(source.itemId, info.width, index) ?: continue
                if (database.getSourceByDownloadId(downloadId) == null) return@withContext
                try {
                    file.writeBytes(bytes)
                } catch (e: IOException) {
                    Timber.w(e)
                    return@withContext
                }
            }
        }

    private suspend fun downloadImages(itemId: UUID) {
        withContext(Dispatchers.IO) {
            val item = repository.getItem(itemId) ?: return@withContext

            val basePath = "images/${item.id}"

            val baseDir = File(appContext.filesDir, basePath)

            // Do not download images if they are already present
            if (baseDir.exists()) return@withContext

            val client = OkHttpClient()
            val uris = mapOf("primary" to item.images.primary, "backdrop" to item.images.backdrop)

            try {
                baseDir.mkdirs()
            } catch (e: IOException) {
                Timber.e(e)
                return@withContext
            }

            for ((name, uri) in uris) {
                if (uri == null) {
                    continue
                }

                val request = Request.Builder().url(uri.toString()).build()

                val imageBytes =
                    try {
                        client.newCall(request).execute().use { response ->
                            if (!response.isSuccessful) {
                                Timber.e("Failed to download image: ${response.code}")
                                continue
                            }

                            response.body.bytes()
                        }
                    } catch (e: IOException) {
                        Timber.e(e)
                        continue
                    }

                try {
                    val file = File(appContext.filesDir, "$basePath/$name")
                    file.writeBytes(imageBytes)
                } catch (e: IOException) {
                    Timber.e(e)
                }
            }
        }
    }

    companion object {
        const val KEY_ITEM_ID = "KEY_ITEM_ID"
        const val KEY_DOWNLOAD_ID = "KEY_DOWNLOAD_ID"
    }
}
