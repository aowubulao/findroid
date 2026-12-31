package dev.jdtech.jellyfin.player.local.domain

import dev.jdtech.jellyfin.models.FindroidEpisode
import dev.jdtech.jellyfin.models.FindroidImages
import dev.jdtech.jellyfin.models.FindroidSeason
import dev.jdtech.jellyfin.models.FindroidSource
import dev.jdtech.jellyfin.models.FindroidSourceType
import dev.jdtech.jellyfin.repository.DownloadReconciler
import dev.jdtech.jellyfin.repository.JellyfinRepository
import java.lang.reflect.Proxy
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.jellyfin.sdk.model.api.BaseItemKind
import org.junit.Assert.assertEquals
import org.junit.Test

class OfflinePlaylistTest {
    @Test
    fun seasonStartsAtFirstCompleteEpisodeAndSkipsUnfinishedDownloads() = runBlocking {
        checkOfflinePlaylist(BaseItemKind.SEASON)
    }

    @Test
    fun openingAnEpisodeDirectlyRecoversTheNextCompletedEpisode() = runBlocking {
        checkOfflinePlaylist(BaseItemKind.EPISODE)
    }

    private suspend fun checkOfflinePlaylist(entry: BaseItemKind) {
        val seasonId = UUID.randomUUID()
        val seriesId = UUID.randomUUID()
        val episodes =
            (1..4).map { index ->
                val id = UUID.randomUUID()
                val completed = index % 2 == 0
                val path = if (completed) "/video/$id" else "/video/$id.download"
                val source =
                    FindroidSource(
                        id.toString(),
                        "Video",
                        FindroidSourceType.LOCAL,
                        path,
                        0,
                        emptyList(),
                    )
                FindroidEpisode(
                    id = id,
                    name = "Episode $index",
                    originalTitle = null,
                    overview = "",
                    indexNumber = index,
                    indexNumberEnd = null,
                    parentIndexNumber = 1,
                    sources = listOf(source),
                    played = false,
                    favorite = false,
                    canPlay = completed,
                    canDownload = false,
                    runtimeTicks = 0,
                    playbackPositionTicks = 0,
                    premiereDate = null,
                    seriesId = seriesId,
                    seriesName = "Series",
                    seasonId = seasonId,
                    seasonName = "Season",
                    communityRating = null,
                    people = emptyList(),
                    images = FindroidImages(),
                    chapters = emptyList(),
                    trickplayInfo = null,
                )
            }
        val season =
            FindroidSeason(
                id = seasonId,
                name = "Season",
                originalTitle = null,
                overview = "",
                seriesId = seriesId,
                seriesName = "Series",
                indexNumber = 1,
                sources = emptyList(),
                episodes = episodes,
                played = false,
                favorite = false,
                canPlay = true,
                canDownload = false,
                unplayedItemCount = null,
                images = FindroidImages(),
            )
        var recovered = false
        val repository =
            Proxy.newProxyInstance(
                JellyfinRepository::class.java.classLoader,
                arrayOf(JellyfinRepository::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getSeason" -> season
                    "getEpisode" -> episodes.single { it.id == args[0] }
                    "getEpisodes" ->
                        if (recovered) episodes
                        else
                            episodes.map {
                                if (it == episodes.last()) it.copy(canPlay = false) else it
                            }
                    "getMediaSources" -> episodes.single { it.id == args[0] }.sources
                    else -> error("Unexpected call to ${method.name}")
                }
            } as JellyfinRepository
        val checked = mutableListOf<UUID>()
        val manager =
            PlaylistManager(
                repository,
                DownloadReconciler {
                    if (it == null) recovered = true else checked.add(it)
                    emptyList()
                },
            )
        val first =
            manager.getInitialItem(
                if (entry == BaseItemKind.SEASON) seasonId else episodes[1].id,
                entry,
            )
        assertEquals(episodes[1].id, first?.itemId)
        assertEquals(episodes[3].id, manager.getNextPlayerItem()?.itemId)
        assertEquals(listOf(episodes[1].id, episodes[3].id), checked)
    }
}
