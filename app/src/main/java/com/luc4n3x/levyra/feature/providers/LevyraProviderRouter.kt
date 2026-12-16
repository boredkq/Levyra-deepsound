package com.luc4n3x.levyra.feature.providers

import com.luc4n3x.levyra.data.PlaybackResolver
import com.luc4n3x.levyra.data.PlaybackSourceIdentity
import com.luc4n3x.levyra.data.YoutubeMusicPlaylistDetail
import com.luc4n3x.levyra.data.YoutubeMusicRepository
import com.luc4n3x.levyra.domain.AlbumDetail
import com.luc4n3x.levyra.domain.AlbumHit
import com.luc4n3x.levyra.domain.ArtistHit
import com.luc4n3x.levyra.domain.PlaylistHit
import com.luc4n3x.levyra.domain.SearchResults
import com.luc4n3x.levyra.domain.Track
import com.luc4n3x.levyra.domain.hasVideoPlaybackPayload
import com.luc4n3x.levyra.nexus.identity.MusicIdentityText
import com.luc4n3x.levyra.feature.source.SourceId
import com.luc4n3x.levyra.player.LevyraMediaCache
import com.luc4n3x.levyra.player.fullyCachedPlaybackTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal const val DEFAULT_PLAYBACK_PROVIDER_TIMEOUT_MS = 32_000L
internal const val DEFAULT_OFFLINE_PROVIDER_TIMEOUT_MS = 62_000L

/** A track belongs to Yandex when its source or id namespace marks it so. */
internal fun isYandexOriginTrack(track: Track): Boolean =
    track.source == "yandex_music" || track.id.startsWith("yandex:")

/** A track belongs to SoundCloud when its source or id namespace marks it so. */
internal fun isSoundCloudOriginTrack(track: Track): Boolean =
    track.source == "soundcloud" || track.id.startsWith("soundcloud:")

interface LevyraCatalogProvider {
    val id: String
    val priority: Int
    /**
     * The source this catalog serves, or null when it is origin-agnostic (e.g. the in-memory
     * cache). The router only queries providers whose source matches the active one (plus the
     * agnostic ones), so switching the active source changes search/browse results.
     */
    val sourceId: SourceId? get() = null
    suspend fun searchEverything(query: String, languageCode: String): SearchResults
    suspend fun albumDetail(album: AlbumHit, languageCode: String): AlbumDetail?
    suspend fun playlist(playlistId: String, languageCode: String, limit: Int): YoutubeMusicPlaylistDetail?
}

interface LevyraPlaybackProvider {
    val id: String
    val priority: Int
    /**
     * Whether this provider should handle [track]. Default true keeps origin-agnostic
     * providers (e.g. the playback cache) and legacy providers unchanged; origin-specific
     * providers override it so a track is only ever resolved by its own source.
     */
    fun owns(track: Track): Boolean = true
    suspend fun resolve(track: Track, videoMode: Boolean): Track
    suspend fun resolveForOffline(track: Track): Track
}

internal class LevyraProviderMissException(message: String) : IOException(message)

data class LevyraProviderHealth(
    val providerId: String,
    val consecutiveFailures: Int,
    val totalSuccesses: Long,
    val totalFailures: Long,
    val averageLatencyMs: Long,
    val circuitOpenUntilMs: Long
)

private class ProviderHealthState {
    val consecutiveFailures = AtomicInteger(0)
    val totalSuccesses = AtomicLong(0L)
    val totalFailures = AtomicLong(0L)
    val latencyTotalMs = AtomicLong(0L)
    val latencySamples = AtomicLong(0L)
    val circuitOpenUntilMs = AtomicLong(0L)
}

class LevyraProviderHealthTracker(
    private val failureThreshold: Int = 3,
    private val cooldownMs: Long = 60_000L
) {
    private val states = ConcurrentHashMap<String, ProviderHealthState>()

    fun available(providerId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        return state(providerId).circuitOpenUntilMs.get() <= nowMs
    }

    fun recordSuccess(providerId: String, latencyMs: Long) {
        val state = state(providerId)
        state.consecutiveFailures.set(0)
        state.totalSuccesses.incrementAndGet()
        state.latencyTotalMs.addAndGet(latencyMs.coerceAtLeast(0L))
        state.latencySamples.incrementAndGet()
        state.circuitOpenUntilMs.set(0L)
    }

    fun recordFailure(providerId: String) {
        val state = state(providerId)
        state.totalFailures.incrementAndGet()
        val failures = state.consecutiveFailures.incrementAndGet()
        if (failures >= failureThreshold) {
            state.circuitOpenUntilMs.set(System.currentTimeMillis() + cooldownMs)
        }
    }

    fun score(providerId: String, priority: Int): Long {
        val state = state(providerId)
        val samples = state.latencySamples.get()
        val latency = if (samples > 0L) state.latencyTotalMs.get() / samples else 750L
        val failurePenalty = state.consecutiveFailures.get().toLong() * 5_000L
        return priority.toLong() * 100_000L + latency + failurePenalty
    }

    fun snapshot(): List<LevyraProviderHealth> {
        return states.entries.map { (id, state) ->
            val samples = state.latencySamples.get()
            LevyraProviderHealth(
                providerId = id,
                consecutiveFailures = state.consecutiveFailures.get(),
                totalSuccesses = state.totalSuccesses.get(),
                totalFailures = state.totalFailures.get(),
                averageLatencyMs = if (samples > 0L) state.latencyTotalMs.get() / samples else 0L,
                circuitOpenUntilMs = state.circuitOpenUntilMs.get()
            )
        }.sortedBy { it.providerId }
    }

    private fun state(providerId: String): ProviderHealthState = states.getOrPut(providerId) { ProviderHealthState() }
}

class YoutubeMusicCatalogProvider(
    private val repository: YoutubeMusicRepository,
    private val generatedMixes: (suspend (String, String, Int) -> YoutubeMusicPlaylistDetail?)? = null
) : LevyraCatalogProvider {
    override val id: String = "youtube_music"
    override val priority: Int = 10
    override val sourceId: SourceId = SourceId.YOUTUBE

    override suspend fun searchEverything(query: String, languageCode: String): SearchResults {
        return repository.searchEverything(query, languageCode)
    }

    override suspend fun albumDetail(album: AlbumHit, languageCode: String): AlbumDetail? {
        return repository.albumDetail(album, languageCode)
    }

    override suspend fun playlist(playlistId: String, languageCode: String, limit: Int): YoutubeMusicPlaylistDetail? {
        return generatedMixes?.invoke(playlistId, languageCode, limit) ?: repository.playlist(playlistId, languageCode, limit)
    }
}

class MemoryCatalogProvider(
    private val repository: YoutubeMusicRepository
) : LevyraCatalogProvider {
    override val id: String = "memory_catalog"
    override val priority: Int = 90

    override suspend fun searchEverything(query: String, languageCode: String): SearchResults {
        val tokens = normalize(query).split(' ').filter { it.length >= 2 }
        val tracks = repository.cachedTracks()
            .asSequence()
            .map { track -> track to relevance(track, tokens) }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .map { it.first }
            .distinctBy { it.id.ifBlank { "${it.title.lowercase()}|${it.artist.lowercase()}" } }
            .take(36)
            .toList()
        return SearchResults(topTrack = tracks.firstOrNull(), songs = tracks)
    }

    override suspend fun albumDetail(album: AlbumHit, languageCode: String): AlbumDetail? = null

    override suspend fun playlist(playlistId: String, languageCode: String, limit: Int): YoutubeMusicPlaylistDetail? = null

    private fun relevance(track: Track, tokens: List<String>): Int {
        if (tokens.isEmpty()) return 0
        val text = normalize("${track.title} ${track.artist} ${track.album}")
        return tokens.count { token -> text.contains(token) } * 10
    }

    private fun normalize(value: String): String = MusicIdentityText.normalize(value)
}

class CachedPlaybackProvider(
    private val resolver: PlaybackResolver
) : LevyraPlaybackProvider {
    override val id: String = "playback_cache"
    override val priority: Int = 0

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override suspend fun resolve(track: Track, videoMode: Boolean): Track {
        return resolver.cached(track, videoMode)
            ?: fullyCachedPlaybackTrack(
                cache = LevyraMediaCache.currentOrNull(),
                track = track,
                videoMode = videoMode
            )?.takeUnless { resolver.awaitsHighQualityUpgrade(track, videoMode) }
            ?: throw LevyraProviderMissException("Stream non presente in cache")
    }

    override suspend fun resolveForOffline(track: Track): Track {
        return resolver.cached(track, false)
            ?: throw LevyraProviderMissException("Stream offline non presente in cache")
    }
}

class LevyraNativePlaybackProvider(
    private val resolver: PlaybackResolver
) : LevyraPlaybackProvider {
    override val id: String = "levyra_native"
    override val priority: Int = 10

    // The YouTube/native resolver must not attempt Yandex- or SoundCloud-origin tracks.
    override fun owns(track: Track): Boolean = !isYandexOriginTrack(track) && !isSoundCloudOriginTrack(track)

    override suspend fun resolve(track: Track, videoMode: Boolean): Track {
        return resolver.resolve(track, videoMode)
    }

    override suspend fun resolveForOffline(track: Track): Track {
        return resolver.resolveForOffline(track)
    }
}

class LevyraProviderRouter(
    catalogProviders: List<LevyraCatalogProvider>,
    playbackProviders: List<LevyraPlaybackProvider>,
    private val healthTracker: LevyraProviderHealthTracker = LevyraProviderHealthTracker(),
    private val catalogTimeoutMs: Long = 18_000L,
    private val playbackTimeoutMs: Long = DEFAULT_PLAYBACK_PROVIDER_TIMEOUT_MS,
    private val offlinePlaybackTimeoutMs: Long = DEFAULT_OFFLINE_PROVIDER_TIMEOUT_MS,
    private val activeSource: () -> SourceId = { SourceId.YOUTUBE }
) {
    private val catalogProviders = catalogProviders.distinctBy { it.id }
    private val playbackProviders = playbackProviders.distinctBy { it.id }

    suspend fun searchEverything(query: String, languageCode: String): SearchResults {
        if (activeSource() == SourceId.HYBRID) {
            return searchHybrid(query, languageCode)
        }
        return executeCatalog("search") { it.searchEverything(query, languageCode) }
    }

    suspend fun albumDetail(album: AlbumHit, languageCode: String): AlbumDetail? {
        var lastError: Throwable? = null
        val preferredSource = if (activeSource() == SourceId.HYBRID) {
            if (album.browseId.startsWith("yandex:")) SourceId.YANDEX else SourceId.YOUTUBE
        } else {
            null
        }
        for (provider in orderedCatalogProviders(preferredSource)) {
            val startedAt = System.nanoTime()
            try {
                val result = withTimeout(catalogTimeoutMs) { provider.albumDetail(album, languageCode) }
                if (result != null && result.tracks.isNotEmpty()) {
                    healthTracker.recordSuccess(provider.id, elapsedMs(startedAt))
                    return result
                }
                if (result != null) {
                    healthTracker.recordFailure(provider.id)
                }
            } catch (error: Throwable) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                lastError = error
                healthTracker.recordFailure(provider.id)
            }
        }
        if (lastError is TimeoutCancellationException) throw IOException("Provider album lento", lastError)
        return null
    }

    suspend fun playlist(playlistId: String, languageCode: String, limit: Int = 150): YoutubeMusicPlaylistDetail? {
        var lastError: Throwable? = null
        val preferredSource = if (activeSource() == SourceId.HYBRID) {
            if (playlistId.startsWith("yandex:")) SourceId.YANDEX else SourceId.YOUTUBE
        } else {
            null
        }
        for (provider in orderedCatalogProviders(preferredSource)) {
            val startedAt = System.nanoTime()
            try {
                val result = withTimeout(catalogTimeoutMs) { provider.playlist(playlistId, languageCode, limit) }
                if (result != null && result.tracks.isNotEmpty()) {
                    healthTracker.recordSuccess(provider.id, elapsedMs(startedAt))
                    return result
                }
                if (result != null) {
                    healthTracker.recordFailure(provider.id)
                }
            } catch (error: Throwable) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                lastError = error
                healthTracker.recordFailure(provider.id)
            }
        }
        if (lastError is TimeoutCancellationException) throw IOException("Provider playlist lento", lastError)
        return null
    }

    suspend fun resolve(track: Track, videoMode: Boolean = false): Track {
        return executePlayback("playback", playbackTimeoutMs, track, videoMode = videoMode) { provider ->
            val result = provider.resolve(track, videoMode)
            if (videoMode && !result.hasVideoPlaybackPayload()) {
                throw LevyraProviderMissException("Provider ${provider.id} privo di una traccia video")
            }
            if (videoMode && (isYandexOriginTrack(track) || isSoundCloudOriginTrack(track)) && track.source.isNotBlank()) {
                result.copy(id = track.id, source = track.source)
            } else {
                result
            }
        }
    }

    suspend fun resolveForOffline(track: Track): Track {
        return executePlayback("offline", offlinePlaybackTimeoutMs, track, videoMode = false) { it.resolveForOffline(track) }
    }

    fun health(): List<LevyraProviderHealth> = healthTracker.snapshot()

    fun diagnostics(): String {
        return health().joinToString(" | ") { item ->
            val circuit = if (item.circuitOpenUntilMs > System.currentTimeMillis()) "open" else "closed"
            "${item.providerId}:ok=${item.totalSuccesses},fail=${item.totalFailures},lat=${item.averageLatencyMs}ms,circuit=$circuit"
        }
    }

    private suspend fun searchHybrid(query: String, languageCode: String): SearchResults {
        val remote = catalogProviders.filter { it.sourceId != null }
        val availableRemote = remote.filter { healthTracker.available(it.id) }.ifEmpty { remote }
        val orderedRemote = availableRemote.sortedWith(
            compareBy<LevyraCatalogProvider> { hybridSourceRank(it.sourceId) }
                .thenBy { healthTracker.score(it.id, it.priority) }
        )

        var lastError: Throwable? = null
        var anyEmptySuccess = false

        if (orderedRemote.isNotEmpty()) {
            val outcomes = coroutineScope {
                orderedRemote.map { provider ->
                    async {
                        val startedAt = System.nanoTime()
                        try {
                            val result = withTimeout(catalogTimeoutMs) { provider.searchEverything(query, languageCode) }
                            healthTracker.recordSuccess(provider.id, elapsedMs(startedAt))
                            provider to Result.success(result)
                        } catch (error: Throwable) {
                            if (error is CancellationException && error !is TimeoutCancellationException) throw error
                            healthTracker.recordFailure(provider.id)
                            provider to Result.failure<SearchResults>(error)
                        }
                    }
                }.awaitAll()
            }

            val nonEmpty = mutableListOf<Pair<LevyraCatalogProvider, SearchResults>>()
            for ((provider, outcome) in outcomes) {
                outcome.fold(
                    onSuccess = { result ->
                        if (result.isEmpty) {
                            anyEmptySuccess = true
                        } else {
                            nonEmpty.add(provider to result)
                        }
                    },
                    onFailure = { error ->
                        lastError = error
                    }
                )
            }

            if (nonEmpty.isNotEmpty()) {
                val mergedSongs = interleaveTracks(nonEmpty.map { it.second.songs })
                val topTrack = nonEmpty.firstNotNullOfOrNull { it.second.topTrack } ?: mergedSongs.firstOrNull()
                val artists = mergeArtists(nonEmpty.flatMap { it.second.artists })
                val albums = mergeAlbums(nonEmpty.flatMap { it.second.albums })
                val playlists = mergePlaylists(nonEmpty.flatMap { it.second.playlists })
                val videos = nonEmpty
                    .firstOrNull { it.first.sourceId == SourceId.YOUTUBE }
                    ?.second
                    ?.videos
                    .orEmpty()
                    .ifEmpty { nonEmpty.firstNotNullOfOrNull { it.second.videos.takeIf(List<Track>::isNotEmpty) }.orEmpty() }
                val discography = nonEmpty.firstNotNullOfOrNull { it.second.discography }
                return SearchResults(
                    topTrack = topTrack,
                    songs = mergedSongs,
                    artists = artists,
                    albums = albums,
                    playlists = playlists,
                    videos = videos,
                    discography = discography
                )
            }
        }

        val fallbackProviders = catalogProviders
            .filter { it.sourceId == null }
            .sortedBy { healthTracker.score(it.id, it.priority) }
        for (provider in fallbackProviders) {
            val startedAt = System.nanoTime()
            try {
                val result = withTimeout(catalogTimeoutMs) { provider.searchEverything(query, languageCode) }
                healthTracker.recordSuccess(provider.id, elapsedMs(startedAt))
                if (!result.isEmpty) return result
                anyEmptySuccess = true
            } catch (error: Throwable) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                lastError = error
                healthTracker.recordFailure(provider.id)
            }
        }

        if (anyEmptySuccess) return SearchResults()
        throw IOException("Nessun provider disponibile per search", lastError)
    }

    private fun hybridSourceRank(source: SourceId?): Int = when (source) {
        SourceId.YOUTUBE -> 0
        SourceId.YANDEX -> 1
        SourceId.SOUNDCLOUD -> 2
        SourceId.HYBRID -> 3
        null -> 4
    }

    private fun interleaveTracks(lists: List<List<Track>>): List<Track> {
        val nonEmpty = lists.filter { it.isNotEmpty() }
        if (nonEmpty.isEmpty()) return emptyList()
        val seen = HashSet<String>()
        val merged = ArrayList<Track>(nonEmpty.sumOf { it.size })
        val maxSize = nonEmpty.maxOf { it.size }
        for (index in 0 until maxSize) {
            for (list in nonEmpty) {
                val track = list.getOrNull(index) ?: continue
                val key = track.id.ifBlank { "${track.title.trim().lowercase()}|${track.artist.trim().lowercase()}" }
                if (seen.add(key)) {
                    merged.add(track)
                }
            }
        }
        return merged
    }

    private fun mergeArtists(items: List<ArtistHit>): List<ArtistHit> =
        items.distinctBy { artist ->
            artist.browseId.trim().ifBlank { MusicIdentityText.normalize(artist.name) }
        }

    private fun mergeAlbums(items: List<AlbumHit>): List<AlbumHit> =
        items.distinctBy { album ->
            album.browseId.trim().ifBlank {
                "${MusicIdentityText.normalize(album.title)}|${MusicIdentityText.normalize(album.artist)}"
            }
        }

    private fun mergePlaylists(items: List<PlaylistHit>): List<PlaylistHit> =
        items.distinctBy { playlist ->
            playlist.playlistId.trim()
                .ifBlank { playlist.browseId.trim() }
                .ifBlank {
                    "${MusicIdentityText.normalize(playlist.title)}|${MusicIdentityText.normalize(playlist.author)}"
                }
        }

    private suspend fun executeCatalog(operation: String, block: suspend (LevyraCatalogProvider) -> SearchResults): SearchResults {
        var lastError: Throwable? = null
        var emptyResult: SearchResults? = null
        for (provider in orderedCatalogProviders()) {
            val startedAt = System.nanoTime()
            try {
                val result = withTimeout(catalogTimeoutMs) { block(provider) }
                healthTracker.recordSuccess(provider.id, elapsedMs(startedAt))
                if (!result.isEmpty) return result
                if (emptyResult == null) emptyResult = result
            } catch (error: Throwable) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                lastError = error
                healthTracker.recordFailure(provider.id)
            }
        }
        emptyResult?.let { return it }
        throw IOException("Nessun provider disponibile per $operation", lastError)
    }

    private suspend fun executePlayback(
        operation: String,
        timeoutMs: Long,
        track: Track,
        videoMode: Boolean = false,
        block: suspend (LevyraPlaybackProvider) -> Track
    ): Track {
        var lastError: Throwable? = null
        for (provider in orderedPlaybackProviders(track, videoMode)) {
            val startedAt = System.nanoTime()
            try {
                val result = withTimeout(timeoutMs) { block(provider) }
                if (result.streamUrl.isNotBlank()) {
                    healthTracker.recordSuccess(provider.id, elapsedMs(startedAt))
                    return result
                }
            } catch (error: LevyraProviderMissException) {
                continue
            } catch (error: Throwable) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                lastError = error
                healthTracker.recordFailure(provider.id)
            }
        }
        throw IOException("Nessun provider disponibile per $operation", lastError)
    }

    private fun orderedCatalogProviders(preferredSource: SourceId? = null): List<LevyraCatalogProvider> {
        val active = activeSource()
        val matching = if (active == SourceId.HYBRID) {
            catalogProviders
        } else {
            catalogProviders.filter { it.sourceId == null || it.sourceId == active }
        }
        val base = matching.ifEmpty { catalogProviders }
        if (preferredSource != null) {
            val (preferred, rest) = base.partition { it.sourceId == preferredSource }
            val (prefAvail, prefCool) = preferred.partition { healthTracker.available(it.id) }
            val (restAvail, restCool) = rest.partition { healthTracker.available(it.id) }
            return prefAvail.sortedBy { healthTracker.score(it.id, it.priority) } +
                prefCool.sortedBy { healthTracker.score(it.id, it.priority) } +
                restAvail.sortedBy { healthTracker.score(it.id, it.priority) } +
                restCool.sortedBy { healthTracker.score(it.id, it.priority) }
        }
        val available = base.filter { healthTracker.available(it.id) }
        val source = available.ifEmpty { base }
        return source.sortedBy { healthTracker.score(it.id, it.priority) }
    }

    private fun orderedPlaybackProviders(track: Track, videoMode: Boolean = false): List<LevyraPlaybackProvider> {
        val owning = if (videoMode && PlaybackSourceIdentity.sourceVideoId(track).isNotBlank()) {
            playbackProviders.filter { it.id != "yandex_music" && it.id != "soundcloud" }
        } else {
            playbackProviders.filter { it.owns(track) }
        }
        val base = owning.ifEmpty { playbackProviders }
        val (available, coolingDown) = base.partition { healthTracker.available(it.id) }
        return available.sortedBy { healthTracker.score(it.id, it.priority) } +
            coolingDown.sortedBy { healthTracker.score(it.id, it.priority) }
    }

    private fun elapsedMs(startedAt: Long): Long = (System.nanoTime() - startedAt).coerceAtLeast(0L) / 1_000_000L
}
